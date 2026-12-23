package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.ProcessDeath
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `sim-web`'s side of the runner: a [SimulatorRuntime] whose simulators run in `sim-run`
 * ([SimulatorRunner]), reached over its Unix socket. This process never starts a simulator, a
 * converter or a jail, and never reads an APK beyond sending its bytes.
 *
 * One connection carries every session; when it breaks, the runner ends them all, and so does this
 * side ([SimulatorProcess.alive] turns false), so the pool sees them end rather than hang.
 */
class RemoteSimulatorRuntime(
  private val socket: File,
  private val onLog: (String) -> Unit = System.err::println,
  /** How long a request that is not a command or a start may take. */
  private val requestTimeoutMillis: Long = 60_000,
  /** How long a start may take: a first conversion of a large app is minutes; the pool's own. */
  private val startTimeoutMillis: Long = TimeUnit.MINUTES.toMillis(10),
) : SimulatorRuntime, Closeable {

  private val lock = Any()
  @Volatile private var link: Link? = null
  @Volatile private var roots: List<String> = emptyList()
  @Volatile private var levels: List<Int> = emptyList()
  @Volatile private var adb: String? = null
  @Volatile private var cachedRuntimeStatus: SimulatorRuntimeStatusV1? = null

  override fun availability(): SimulatorRuntime.Availability =
    try {
      val hello = request(buildJsonObject { put("op", "hello") }) as? JsonObject
      roots =
        (hello?.get("hostRoots") as? JsonArray)
          ?.mapNotNull { it.jsonPrimitive.contentOrNull }
          .orEmpty()
      levels =
        (hello?.get("sdks") as? JsonArray)
          ?.mapNotNull { it.jsonPrimitive.contentOrNull?.toIntOrNull() }
          .orEmpty()
      adb = hello?.get("adb")?.jsonPrimitive?.contentOrNull
      cachedRuntimeStatus =
        (hello?.get("runtimeStatus") as? JsonObject)?.let { el ->
          runCatching {
            RunnerWire.json.decodeFromJsonElement(SimulatorRuntimeStatusV1.serializer(), el)
          }
            .getOrNull()
        }
      SimulatorRunner.availabilityOf(hello?.get("availability") as? JsonObject)
    } catch (e: Exception) {
      SimulatorRuntime.Availability.Unavailable(
        SimulatorRuntime.UNAVAILABLE_SIMULATOR,
        "the simulator runner at $socket is not answering (${e.message})",
      )
    }

  override fun hostRoots(): List<String> = roots

  override fun sdks(): List<Int> = levels.ifEmpty { super.sdks() }

  override fun adbUnavailableReason(): String? =
    when (val said = adb) {
      null -> super.adbUnavailableReason()
      SimulatorRunner.ADB_READY -> null
      else -> said
    }

  override fun runtimeStatus(): SimulatorRuntimeStatusV1? = cachedRuntimeStatus

  override fun start(
    launch: SimulatorLaunch,
    onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ): SimulatorProcess {
    val shas = launch.apks.mapValues { (_, apk) -> ensureApk(apk) }
    val current = connect()
    val process = RemoteProcess(launch.sessionId, current, onEvent)
    current.sessions[launch.sessionId] = process
    try {
      request(
        buildJsonObject {
          put("op", "start")
          put("session", launch.sessionId)
          put("mode", launch.mode.id)
          put(
            "apks",
            buildJsonObject { shas.forEach { (device, sha) -> put(device.id, sha) } },
          )
          put(
            "packages",
            buildJsonObject { launch.packages.forEach { (device, pkg) -> put(device.id, pkg) } },
          )
          put("network", launch.network)
          put("launcher", launch.launcher)
          put("allowHosts", buildJsonArray { launch.allowHosts.sorted().forEach { add(it) } })
          if (launch.hostApproval) put("hostApproval", true)
          launch.memoryMb?.let { put("memoryMb", it) }
          launch.httpProxy?.let { put("httpProxy", it) }
          launch.proxyCaPem?.let { put("proxyCaPem", it) }
          if (!launch.builtInFirebaseAuth) put("builtInFirebaseAuth", false)
          launch.launchState?.let { put("launchState", it) }
          if (launch.adb) put("adb", true)
          put("setups", SimulatorRunner.setupsJson(launch.setups))
          put("deferred", buildJsonArray { launch.deferred.forEach { add(it.id) } })
          if (launch.restoreData.isNotEmpty()) {
            put(
              "restoreData",
              buildJsonObject {
                launch.restoreData.forEach { (device, zip) ->
                  put(device.id, java.util.Base64.getEncoder().encodeToString(zip))
                }
              },
            )
          }
        },
        startTimeoutMillis,
        current,
      )
    } catch (e: Exception) {
      current.sessions.remove(launch.sessionId)
      // A start that failed or timed out here may still finish there: cancel it, so the runner
      // ends whatever it starts.
      if (current.open) {
        runCatching {
          current.request(
            buildJsonObject {
              put("op", "close")
              put("session", launch.sessionId)
            },
            requestTimeoutMillis,
          )
        }
      }
      throw e
    }
    return process
  }

  // The runner keeps the Google Fonts cache; sim-web asks it for what a player fetches. Fonts are
  // public, and a face is only ever served as a font, so nothing here trusts the runner's bytes.
  private val googleFonts =
    object : GoogleFontSource {
      // A runner that is down or refuses has no fonts to give: the player falls back, as offline.
      override fun manifest(family: String): String? = runCatching {
        request(
            buildJsonObject {
              put("op", "googleFontManifest")
              put("family", family)
            },
          )
          ?.jsonPrimitive
          ?.contentOrNull
      }
        .getOrNull()

      override fun file(family: String, name: String): ByteArray? = runCatching {
        fetch(family, name)
      }
        .getOrNull()

      private fun fetch(family: String, name: String): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
          val piece =
            request(
              buildJsonObject {
                put("op", "googleFontFile")
                put("family", family)
                put("file", name)
                put("offset", out.size())
              },
            )
              as? JsonObject ?: return null
          val size = piece["size"]?.jsonPrimitive?.longOrNull ?: return null
          val data =
            Base64.getDecoder().decode(piece["data"]?.jsonPrimitive?.contentOrNull.orEmpty())
          if (size > MAX_FONT || data.isEmpty() && out.size() < size) return null
          out.write(data)
          if (out.size() >= size) return out.toByteArray()
        }
      }
    }

  override fun googleFonts(): GoogleFontSource = googleFonts

  override fun isPrepared(apk: File): Boolean = runCatching {
    val sha = shaOf(apk)
    request(
        buildJsonObject {
          put("op", "isPrepared")
          put("sha", sha)
        },
      )
      ?.jsonPrimitive
      ?.contentOrNull == "true"
  }
    .getOrDefault(false)

  override fun prepare(apk: File) {
    val sha = ensureApk(apk)
    request(
      buildJsonObject {
        put("op", "prepare")
        put("sha", sha)
      },
      startTimeoutMillis,
    )
  }

  private val uploadLocks = ConcurrentHashMap<String, Any>()

  private fun shaOf(apk: File): String =
    apk.nameWithoutExtension.lowercase().takeIf { SHA256.matches(it) }
      ?: ee.schimke.composeai.simulator.launch.ApkConversionCache.rememberedSha256(apk)

  /**
   * The runner has [apk] by its SHA-256, sent now in chunks if it had not. One check-and-upload at
   * a time per SHA-256: two sessions booting the same new APK would otherwise both send it.
   */
  private fun ensureApk(apk: File): String {
    val sha = shaOf(apk)
    synchronized(uploadLocks.computeIfAbsent(sha) { Any() }) { upload(apk, sha) }
    return sha
  }

  private fun upload(apk: File, sha: String) {
    val has =
      request(
        buildJsonObject {
          put("op", "hasApk")
          put("sha", sha)
        },
      )
    if (has?.jsonPrimitive?.contentOrNull == "true") return
    var offset = 0L
    apk.inputStream().use { input ->
      val buffer = ByteArray(RunnerWire.APK_CHUNK)
      while (true) {
        val n = input.readNBytes(buffer, 0, buffer.size)
        if (n <= 0) break
        request(
          buildJsonObject {
            put("op", "apkChunk")
            put("sha", sha)
            put("offset", offset)
            put("data", Base64.getEncoder().encodeToString(buffer.copyOf(n)))
          },
        )
        offset += n
      }
    }
    request(
      buildJsonObject {
        put("op", "apkDone")
        put("sha", sha)
      },
    )
  }

  private fun request(
    body: JsonObject,
    timeoutMillis: Long = requestTimeoutMillis,
    on: Link = connect(),
  ): JsonElement? = on.request(body, timeoutMillis)

  private fun connect(): Link =
    synchronized(lock) {
      link?.takeIf { it.open }
        ?: Link(
            SocketChannel.open(StandardProtocolFamily.UNIX).apply {
              connect(UnixDomainSocketAddress.of(socket.toPath()))
            },
          )
          .also { link = it }
    }

  override fun close() {
    link?.close()
  }

  /** One connection to the runner: requests by id, and its sessions' events and exits. */
  private inner class Link(private val channel: SocketChannel) : Closeable {
    private val input = DataInputStream(BufferedInputStream(RunnerWire.input(channel)))
    private val output = DataOutputStream(BufferedOutputStream(RunnerWire.output(channel)))
    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    val sessions = ConcurrentHashMap<String, RemoteProcess>()
    @Volatile var open = true

    init {
      Thread({ read() }, "sim-web-runner").apply {
        isDaemon = true
        start()
      }
    }

    fun request(body: JsonObject, timeoutMillis: Long): JsonElement? {
      check(open) { "the simulator runner connection closed" }
      val id = ids.incrementAndGet()
      val future = CompletableFuture<JsonObject>()
      pending[id] = future
      try {
        RunnerWire.write(output, JsonObject(body + ("id" to JsonPrimitive(id))))
        val reply =
          try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS)
          } catch (_: TimeoutException) {
            throw SimulatorCommandException("the simulator runner did not answer in time")
          } catch (e: ExecutionException) {
            throw SimulatorCommandException(e.cause?.message ?: "the simulator runner failed")
          }
        if (reply["ok"]?.jsonPrimitive?.contentOrNull != "true") {
          throw SimulatorCommandException(
            reply["error"]?.jsonPrimitive?.contentOrNull ?: "the simulator runner refused",
          )
        }
        return reply["result"]?.takeUnless { it is JsonNull }
      } catch (e: IOException) {
        close()
        throw SimulatorCommandException("the simulator runner connection failed: ${e.message}")
      } finally {
        pending.remove(id)
      }
    }

    private fun read() {
      try {
        while (true) {
          val frame = RunnerWire.read(input) ?: break
          val id = frame["id"]?.jsonPrimitive?.longOrNull
          if (id != null) {
            pending[id]?.complete(frame)
            continue
          }
          val session = frame["session"]?.jsonPrimitive?.contentOrNull ?: continue
          val process = sessions[session] ?: continue
          when (frame["type"]?.jsonPrimitive?.contentOrNull) {
            "event" -> {
              val device = SimulatorDevice.of(frame["device"]?.jsonPrimitive?.contentOrNull)
              val event = frame["event"] as? JsonObject
              if (device != null && event != null) {
                runCatching { process.onEvent(device, event) }
                  .onFailure { onLog("sim-web: simulator event: $it") }
              }
            }
            "exit" -> {
              process.death = (frame["death"] as? JsonObject)?.let(SimulatorRunner::deathOf)
              process.exited = true
            }
          }
        }
      } catch (e: IOException) {
        onLog("sim-web: the simulator runner connection failed: ${e.message}")
      } finally {
        close()
      }
    }

    override fun close() {
      if (!open) return
      open = false
      runCatching { channel.close() }
      // The runner ends this connection's sessions; so does this side, at once.
      sessions.values.forEach { it.exited = true }
      pending.values.forEach {
        it.completeExceptionally(IOException("the simulator runner connection closed"))
      }
    }
  }

  /** A session running in the runner, as the pool sees it. */
  private inner class RemoteProcess(
    private val sessionId: String,
    private val link: Link,
    val onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ) : SimulatorProcess {
    @Volatile var exited = false
    @Volatile var death: ProcessDeath? = null

    override fun death(): ProcessDeath? = death

    override val alive: Boolean
      get() = !exited && link.open

    private fun op(
      name: String,
      timeoutMillis: Long = requestTimeoutMillis,
      extra: JsonObjectBuilder.() -> Unit = {},
    ) =
      request(
        buildJsonObject {
          put("op", name)
          put("session", sessionId)
          extra()
        },
        timeoutMillis,
        link,
      )

    override fun command(
      device: SimulatorDevice,
      command: JsonObject,
      timeoutMillis: Long,
    ): JsonElement? =
      op("command", timeoutMillis + 5_000) {
        put("device", device.id)
        put("command", command)
        put("timeoutMillis", timeoutMillis)
      }

    override fun stderrTail(): List<String> = runCatching {
      (op("stderrTail") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
    }
      .getOrNull()
      .orEmpty()

    override fun sample(): ProcessMeter.Sample? =
      (runCatching { op("sample") }.getOrNull() as? JsonObject)?.let {
        val rss = it["rssMb"]?.jsonPrimitive?.longOrNull ?: return null
        val cpu = it["cpuSeconds"]?.jsonPrimitive?.doubleOrNull ?: return null
        ProcessMeter.Sample(rss, cpu)
      }

    override fun pause() {
      op("pause")
    }

    override fun resume() {
      op("resume")
    }

    override fun startDevice(device: SimulatorDevice, setup: SimulatorDeviceSetup?) {
      try {
        // A start converts nothing (the launch did) but boots a JVM.
        op("startDevice", startTimeoutMillis) {
          put("device", device.id)
          setup?.let { put("setups", SimulatorRunner.setupsJson(mapOf(device to it))) }
        }
      } catch (e: SimulatorCommandException) {
        throw e
      } catch (e: Exception) {
        throw SimulatorCommandException(e.message ?: "$e")
      }
    }

    /**
     * A connection of its own: the shared one carries whole JSON frames, and a video stream or an
     * install would hold up every other session's.
     */
    override fun connectAdb(): SocketChannel {
      if (!alive) throw SimulatorCommandException("the session has ended")
      val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
      // A runner that takes the connection and never answers is not waited for.
      val answered = CompletableFuture<Unit>()
      answered.orTimeout(ADB_CONNECT_MILLIS, TimeUnit.MILLISECONDS).whenComplete { _, late ->
        if (late != null) runCatching { channel.close() }
      }
      try {
        channel.connect(UnixDomainSocketAddress.of(socket.toPath()))
        RunnerWire.write(
          DataOutputStream(BufferedOutputStream(RunnerWire.output(channel))),
          buildJsonObject {
            put("id", 1)
            put("op", "adb")
            put("session", sessionId)
          },
        )
        // Unbuffered: what follows the answer is the device's, for whoever holds the channel.
        val reply =
          RunnerWire.read(DataInputStream(RunnerWire.input(channel)))
            ?: throw IOException("the simulator runner has no room for another adb connection")
        if (reply["ok"]?.jsonPrimitive?.contentOrNull != "true") {
          throw IOException(reply["error"]?.jsonPrimitive?.contentOrNull ?: "refused")
        }
        answered.complete(Unit)
        return channel
      } catch (e: IOException) {
        answered.complete(Unit)
        runCatching { channel.close() }
        throw SimulatorCommandException("could not connect to the device's adb: ${e.message}")
      }
    }

    override fun close() {
      link.sessions.remove(sessionId)
      exited = true
      if (link.open) runCatching { op("close") }
    }
  }

  private companion object {
    val SHA256 = Regex("[0-9a-f]{64}")

    /** Longer than the runner waits for the device. */
    const val ADB_CONNECT_MILLIS: Long = 15_000

    /** The largest face the runner's cache keeps ([GoogleFonts]): 16 MB. */
    const val MAX_FONT: Long = 16L * 1024 * 1024
  }
}
