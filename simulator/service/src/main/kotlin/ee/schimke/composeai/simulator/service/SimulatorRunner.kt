package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.ProcessDeath
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `sim-run`: the half of the simulator service that runs app code, and holds no secret.
 *
 * It owns the launcher (and its jail), the converted-APK cache and a store of the APKs `sim-web`
 * sent it, and answers `sim-web` over one Unix socket ([RunnerWire]). `sim-web` holds the GitHub
 * App key, the cookie secret and the admin token, serves the pages, and never runs or parses an
 * app; a jail escape lands here, in a process with none of those, under another user.
 *
 * Every session belongs to the connection that started it, and ends when that connection does:
 * nothing keeps running for a `sim-web` that has gone.
 */
class SimulatorRunner(
  private val runtime: SimulatorRuntime,
  /** The APKs `sim-web` sent, by SHA-256: `<sha>.apk`, each verified before it is kept. */
  private val apkStore: File,
  private val onLog: (String) -> Unit = System.err::println,
  /** Requests answered at once; more wait in a bounded queue, and past that are refused. */
  threads: Int = 32,
) : Closeable {

  private val pool =
    ThreadPoolExecutor(
      threads,
      threads,
      30,
      TimeUnit.SECONDS,
      java.util.concurrent.ArrayBlockingQueue(256),
      { r -> Thread(r, "sim-run-request").apply { isDaemon = true } },
    )
  private val watcher = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "sim-run-exits").apply { isDaemon = true }
  }
  private val connections = ConcurrentHashMap.newKeySet<Connection>()
  @Volatile private var server: ServerSocketChannel? = null

  init {
    apkStore.mkdirs()
    watcher.scheduleWithFixedDelay(
      { connections.forEach { it.reportExits() } },
      1,
      1,
      TimeUnit.SECONDS,
    )
  }

  /**
   * Listens on [socket], readable and writable by this user and its group only (`sim-web` is in the
   * group), and serves connections until [close].
   */
  fun serve(socket: File): SimulatorRunner {
    val file = socket.absoluteFile
    file.parentFile?.mkdirs()
    file.delete()
    val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    try {
      channel.bind(UnixDomainSocketAddress.of(file.toPath()))
      runCatching {
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-rw----"))
      }
    } catch (e: Throwable) {
      runCatching { channel.close() }
      throw e
    }
    server = channel
    Thread(
        {
          while (channel.isOpen) {
            val client = runCatching { channel.accept() }.getOrNull() ?: break
            if (connections.size >= MAX_CONNECTIONS) {
              runCatching { client.close() }
              continue
            }
            val connection = Connection(client)
            connections += connection
            Thread({ connection.run() }, "sim-run-connection").apply {
              isDaemon = true
              start()
            }
          }
        },
        "sim-run-accept",
      )
      .apply {
        isDaemon = true
        start()
      }
    onLog("sim-run: listening on $file")
    return this
  }

  override fun close() {
    runCatching { server?.close() }
    connections.forEach { it.close() }
    watcher.shutdownNow()
    pool.shutdownNow()
    runtime.close()
  }

  private inner class Connection(private val channel: SocketChannel) : Closeable {
    private val input = DataInputStream(BufferedInputStream(RunnerWire.input(channel)))
    private val output = DataOutputStream(BufferedOutputStream(RunnerWire.output(channel)))
    val sessions = ConcurrentHashMap<String, SimulatorProcess>()
    private val reportedExit = ConcurrentHashMap.newKeySet<String>()
    private val uploads = ConcurrentHashMap<String, Upload>()
    /** Sessions `sim-web` closed while they were still starting: ended as soon as they start. */
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    /** Guards [closed] and [sessions] together, so no start registers on a closed connection. */
    private val lock = Any()
    private var closed = false

    fun run() {
      try {
        while (true) {
          val frame = RunnerWire.read(input) ?: break
          val id = frame["id"]?.jsonPrimitive?.longOrNull ?: continue
          if (frame["op"]?.jsonPrimitive?.contentOrNull == "adb") {
            // The rest of this connection is the device's adb, not frames.
            adb(id, frame)
            break
          }
          try {
            pool.execute { answer(id, frame) }
          } catch (_: RejectedExecutionException) {
            send(error(id, "the runner is busy"))
          }
        }
      } catch (e: IOException) {
        onLog("sim-run: connection failed: ${e.message}")
      } finally {
        close()
      }
    }

    /**
     * Turns this connection into one to a session's adb transport: `ok`, then its bytes both ways
     * until either ends. A session belongs to the connection that started it, so it is looked for
     * on all of them; the socket admits only `sim-web`, which checked who asks.
     */
    private fun adb(id: Long, frame: JsonObject) {
      val session = frame["session"]?.jsonPrimitive?.contentOrNull.orEmpty()
      val device =
        try {
          val process = connections.firstNotNullOfOrNull { it.sessions[session] }
          requireNotNull(process) { "no session $session" }.connectAdb()
        } catch (e: Exception) {
          return send(error(id, e.message ?: "$e"))
        }
      device.use {
        send(
          buildJsonObject {
            put("id", id)
            put("ok", true)
          },
        )
        RunnerWire.relay(input, channel, device)
      }
    }

    private fun answer(id: Long, frame: JsonObject) {
      val reply =
        try {
          buildJsonObject {
            put("id", id)
            put("ok", true)
            handle(frame)?.let { put("result", it) }
          }
        } catch (e: SimulatorCommandException) {
          error(id, e.message ?: "the command failed")
        } catch (e: IllegalArgumentException) {
          error(id, e.message ?: "bad request")
        } catch (e: Exception) {
          error(id, "${e.javaClass.simpleName}: ${e.message}")
        }
      send(reply)
    }

    private fun handle(frame: JsonObject): JsonElement? {
      fun string(name: String): String =
        requireNotNull(frame[name]?.jsonPrimitive?.contentOrNull) { "$name is required" }
      fun session(): SimulatorProcess {
        val id = string("session")
        return requireNotNull(sessions[id]) { "no session $id" }
      }
      return when (val op = string("op")) {
        "hello" ->
          buildJsonObject {
            put("availability", availabilityJson(runtime.availability()))
            put(
              "hostRoots",
              buildJsonArray { runtime.hostRoots().forEach { add(JsonPrimitive(it)) } },
            )
            // Absent from a runner that has no adb, which sim-web then does not offer.
            put("adb", runtime.adbUnavailableReason() ?: ADB_READY)
            put("sdks", buildJsonArray { runtime.sdks().forEach { add(JsonPrimitive(it)) } })
            runtime.runtimeStatus()?.let { rs ->
              put(
                "runtimeStatus",
                RunnerWire.json.encodeToJsonElement(SimulatorRuntimeStatusV1.serializer(), rs),
              )
            }
          }
        // The Google Fonts this runner's simulators were handed, for sim-web to serve a player.
        "googleFontManifest" ->
          runtime.googleFonts()?.manifest(string("family"))?.let(::JsonPrimitive)
        // A face's file, in pieces that fit a frame once encoded: [offset, offset + length).
        "googleFontFile" -> {
          val bytes = runtime.googleFonts()?.file(string("family"), string("file")) ?: return null
          val offset = requireNotNull(frame["offset"]?.jsonPrimitive?.longOrNull) { "offset" }
          require(offset in 0..bytes.size.toLong()) { "offset" }
          val end = minOf(bytes.size.toLong(), offset + FONT_CHUNK).toInt()
          buildJsonObject {
            put("size", bytes.size)
            put("data", Base64.getEncoder().encodeToString(bytes.copyOfRange(offset.toInt(), end)))
          }
        }
        "hasApk" -> JsonPrimitive(storedApk(sha(string("sha"))).isFile)
        // Converted already? False for an APK this runner has never been sent.
        "isPrepared" -> {
          val apk = storedApk(sha(string("sha")))
          JsonPrimitive(apk.isFile && runtime.isPrepared(apk))
        }
        // Convert ahead of any session (sim-web's prewarm): blocks until it is converted.
        "prepare" -> {
          val apk = storedApk(sha(string("sha")))
          require(apk.isFile) { "apk_missing:${string("sha")}" }
          runtime.prepare(apk)
          null
        }
        "apkChunk" -> {
          val sha = sha(string("sha"))
          val offset = requireNotNull(frame["offset"]?.jsonPrimitive?.longOrNull) { "offset" }
          val bytes = Base64.getDecoder().decode(string("data"))
          uploads.computeIfAbsent(sha) { Upload(sha) }.write(offset, bytes)
          null
        }
        "apkDone" -> {
          val sha = sha(string("sha"))
          val upload = requireNotNull(uploads.remove(sha)) { "no upload of $sha" }
          upload.finish(storedApk(sha))
          null
        }
        "start" -> {
          val sessionId = string("session")
          require(SESSION_ID.matches(sessionId)) { "a session id is 1-64 of [A-Za-z0-9_-]" }
          require(!sessions.containsKey(sessionId)) { "session $sessionId exists" }
          val mode = requireNotNull(SimulatorMode.of(string("mode"))) { "unknown mode" }
          val apks =
            requireNotNull(frame["apks"] as? JsonObject) { "apks is required" }
              .mapKeys { (device, _) -> requireNotNull(SimulatorDevice.of(device)) { device } }
              .mapValues { (_, sha) ->
                val file = storedApk(sha(sha.jsonPrimitive.content))
                require(file.isFile) { "apk_missing:${sha.jsonPrimitive.content}" }
                file
              }
          require(apks.keys == mode.devices.toSet()) { "the APKs are not ${mode.id}'s devices" }
          val packages =
            (frame["packages"] as? JsonObject)
              ?.mapNotNull { (device, pkg) ->
                SimulatorDevice.of(device)?.let { it to pkg.jsonPrimitive.content }
              }
              ?.toMap()
              .orEmpty()
          val process =
            runtime.start(
              SimulatorLaunch(
                sessionId = sessionId,
                mode = mode,
                apks = apks,
                packages = packages,
                network = string("network"),
                launcher = frame["launcher"]?.jsonPrimitive?.contentOrNull == "true",
                // Checked again here: sim-web is trusted, but a host list is what opens the
                // network.
                allowHosts =
                  (frame["allowHosts"] as? kotlinx.serialization.json.JsonArray)
                    ?.map { it.jsonPrimitive.content }
                    ?.onEach {
                      require(SimulatorAppConfig.ALLOW_HOST.matches(it)) { "allowHosts: $it" }
                    }
                    ?.toSet()
                    .orEmpty(),
                hostApproval = frame["hostApproval"]?.jsonPrimitive?.contentOrNull == "true",
                httpProxy =
                  frame["httpProxy"]?.jsonPrimitive?.contentOrNull?.also {
                    require(SimulatorAppConfig.HTTP_PROXY.matches(it)) { "httpProxy: $it" }
                  },
                proxyCaPem = frame["proxyCaPem"]?.jsonPrimitive?.contentOrNull,
                builtInFirebaseAuth =
                  frame["builtInFirebaseAuth"]?.jsonPrimitive?.contentOrNull != "false",
                memoryMb =
                  frame["memoryMb"]?.jsonPrimitive?.contentOrNull?.let {
                    val mb = requireNotNull(it.toIntOrNull()) { "memoryMb: $it" }
                    require(mb in SimulatorAppConfig.MEMORY_MB_RANGE) { "memoryMb: $mb" }
                    mb
                  },
                setups =
                  setupsOf(frame["setups"] as? JsonObject).also {
                    require(it.keys.all { d -> d in apks }) { "setups name devices without an APK" }
                  },
                deferred =
                  (frame["deferred"] as? kotlinx.serialization.json.JsonArray)
                    ?.map {
                      requireNotNull(SimulatorDevice.of(it.jsonPrimitive.content)) { "deferred" }
                    }
                    ?.toSet()
                    .orEmpty(),
                restoreData =
                  (frame["restoreData"] as? JsonObject)
                    ?.map { (device, zip) ->
                      val d = requireNotNull(SimulatorDevice.of(device)) { "restoreData: $device" }
                      require(d in apks) { "restoreData names a device without an APK" }
                      d to Base64.getDecoder().decode(zip.jsonPrimitive.content)
                    }
                    ?.toMap()
                    .orEmpty(),
                launchState =
                  (frame["launchState"] as? JsonObject)?.let(SimulatorFixture::launchState),
                adb = frame["adb"]?.jsonPrimitive?.contentOrNull == "true",
              ),
            ) { device, event ->
              send(
                buildJsonObject {
                  put("type", "event")
                  put("session", sessionId)
                  put("device", device.id)
                  put("event", event)
                },
              )
            }
          // A start can take minutes (a first conversion); the connection may have closed, or the
          // session been cancelled, meanwhile. Either way the new simulator ends here, untracked by
          // nothing.
          val kept =
            synchronized(lock) {
              if (closed || cancelled.remove(sessionId)) false
              else {
                sessions[sessionId] = process
                true
              }
            }
          if (!kept) {
            runCatching { process.close() }
            throw IllegalArgumentException("session $sessionId was closed while it started")
          }
          null
        }
        "command" -> {
          val device = requireNotNull(SimulatorDevice.of(string("device"))) { "unknown device" }
          val command = requireNotNull(frame["command"] as? JsonObject) { "command is required" }
          val timeout = (frame["timeoutMillis"]?.jsonPrimitive?.longOrNull ?: 30_000L)
          session().command(device, command, timeout.coerceIn(1L, MAX_COMMAND_MILLIS))
        }
        "stderrTail" -> buildJsonArray { session().stderrTail().forEach { add(JsonPrimitive(it)) } }
        "sample" -> {
          val process = session()
          val pids = process.pids()
          (if (pids.isEmpty()) process.sample() else ProcessMeter.sample(pids))?.let {
            buildJsonObject {
              put("rssMb", it.rssMb)
              put("cpuSeconds", it.cpuSeconds)
            }
          }
        }
        "startDevice" -> {
          val device = requireNotNull(SimulatorDevice.of(string("device"))) { "unknown device" }
          val setup = setupsOf(frame["setups"] as? JsonObject)
          require(setup.keys.all { it == device }) { "setups name another device" }
          session().startDevice(device, setup[device])
          null
        }
        "pause" -> session().pause().let { null }
        "resume" -> session().resume().let { null }
        "close" -> {
          val id = string("session")
          require(SESSION_ID.matches(id)) { "a session id is 1-64 of [A-Za-z0-9_-]" }
          val process =
            synchronized(lock) {
              sessions.remove(id)
                ?: run {
                  // Still starting (or never started): end it when it does.
                  if (cancelled.size < MAX_CANCELLED) cancelled += id
                  null
                }
            }
          process?.close()
          reportedExit.remove(id)
          null
        }
        else -> throw IllegalArgumentException("unknown op $op")
      }
    }

    fun reportExits() {
      for ((id, process) in sessions) {
        if (!process.alive && reportedExit.add(id)) {
          send(
            buildJsonObject {
              put("type", "exit")
              put("session", id)
              process.death()?.let { put("death", deathJson(it)) }
            },
          )
        }
      }
    }

    private fun send(frame: JsonObject) {
      runCatching { RunnerWire.write(output, frame) }
    }

    override fun close() {
      if (!connections.remove(this)) return
      // Nothing outlives the sim-web that started it, including a start still in progress, which
      // sees [closed] when it finishes.
      val running =
        synchronized(lock) {
          closed = true
          sessions.values.toList().also { sessions.clear() }
        }
      running.forEach { runCatching { it.close() } }
      uploads.values.forEach { it.abandon() }
      runCatching { channel.close() }
    }
  }

  /** One APK arriving in chunks, written to a part file and verified against its name. */
  private inner class Upload(private val sha: String) {
    private val part = File(apkStore, ".$sha.part-${System.nanoTime()}")
    private var written = 0L

    @Synchronized
    fun write(offset: Long, bytes: ByteArray) {
      require(offset == written) { "an APK arrives in order: expected $written, not $offset" }
      require(written + bytes.size <= MAX_APK_BYTES) { "an APK is at most $MAX_APK_BYTES bytes" }
      RandomAccessFile(part, "rw").use {
        it.seek(offset)
        it.write(bytes)
      }
      written += bytes.size
    }

    @Synchronized
    fun finish(target: File) {
      val actual = sha256(part)
      if (actual != sha) {
        part.delete()
        throw IllegalArgumentException("the APK's SHA-256 is $actual, not $sha")
      }
      Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    fun abandon() {
      part.delete()
    }
  }

  private fun storedApk(sha: String): File = File(apkStore, "$sha.apk")

  private fun error(id: Long, message: String): JsonObject = buildJsonObject {
    put("id", id)
    put("ok", false)
    put("error", message.take(2_000))
  }

  companion object {
    /**
     * The most of a font file one `googleFontFile` answer carries: 4 MB, about 5.4 once encoded.
     */
    const val FONT_CHUNK: Long = 4L * 1024 * 1024

    const val MAX_CONNECTIONS: Int = 4

    /** `hello`'s `adb` when sessions can be adb devices; anything else is why not. */
    const val ADB_READY: String = "ready"
    const val MAX_APK_BYTES: Long = 512L * 1024 * 1024
    const val MAX_COMMAND_MILLIS: Long = 120_000
    private const val MAX_CANCELLED = 1_024
    private val SESSION_ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val SHA256 = Regex("[0-9a-f]{64}")

    private fun sha(value: String): String =
      value.lowercase().also { require(SHA256.matches(it)) { "a SHA-256 is 64 hex digits" } }

    internal fun sha256(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
          val n = input.read(buffer)
          if (n < 0) break
          digest.update(buffer, 0, n)
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun availabilityJson(availability: SimulatorRuntime.Availability): JsonObject =
      when (availability) {
        SimulatorRuntime.Availability.Ready -> buildJsonObject { put("ready", true) }
        is SimulatorRuntime.Availability.Unavailable ->
          buildJsonObject {
            put("ready", false)
            put("code", availability.code)
            put("reason", availability.reason)
          }
      }

    /** [death] on the wire, for the `exit` frame. */
    internal fun deathJson(death: ProcessDeath): JsonObject = buildJsonObject {
      put("exitCode", death.exitCode)
      death.signal?.let { put("signal", it) }
      put("outOfMemory", death.outOfMemory)
      put("reason", death.reason)
    }

    /** An `exit` frame's `death`, or null when it is not one. */
    internal fun deathOf(json: JsonObject): ProcessDeath? {
      val exitCode = json["exitCode"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return null
      val reason = json["reason"]?.jsonPrimitive?.contentOrNull ?: return null
      return ProcessDeath(
        exitCode = exitCode,
        signal = json["signal"]?.jsonPrimitive?.contentOrNull,
        outOfMemory = json["outOfMemory"]?.jsonPrimitive?.contentOrNull == "true",
        // A sentence for viewers: bounded, whatever the runner sends.
        reason = reason.take(MAX_DEATH_REASON),
      )
    }

    private const val MAX_DEATH_REASON = 300

    /** Each device's setup on the wire: `{"watch":{"profile":"watch-small","sdk":34}}`. */
    internal fun setupsJson(setups: Map<SimulatorDevice, SimulatorDeviceSetup>): JsonObject =
      buildJsonObject {
        setups.forEach { (device, setup) ->
          put(
            device.id,
            buildJsonObject {
              setup.profile?.let { put("profile", it) }
              setup.sdk?.let { put("sdk", it) }
            },
          )
        }
      }

    /**
     * [setupsJson] read back, checked again: a profile is one of [SimulatorDeviceProfile.ALL] for
     * that device, and a level in [SimulatorDeviceSetup.SDK_RANGE].
     */
    internal fun setupsOf(json: JsonObject?): Map<SimulatorDevice, SimulatorDeviceSetup> =
      json.orEmpty().entries.associate { (id, value) ->
        val device = requireNotNull(SimulatorDevice.of(id)) { "setups: unknown device $id" }
        val fields = value as? JsonObject ?: throw IllegalArgumentException("setups.$id")
        val profile = fields["profile"]?.jsonPrimitive?.contentOrNull
        require(profile == null || SimulatorDeviceProfile.of(profile)?.device == device) {
          "setups.$id: unknown profile $profile"
        }
        val sdk =
          fields["sdk"]?.jsonPrimitive?.contentOrNull?.let {
            requireNotNull(it.toIntOrNull()?.takeIf { l -> l in SimulatorDeviceSetup.SDK_RANGE }) {
              "setups.$id: sdk $it"
            }
          }
        device to SimulatorDeviceSetup(profile, sdk)
      }

    internal fun availabilityOf(json: JsonObject?): SimulatorRuntime.Availability =
      if (json?.get("ready")?.jsonPrimitive?.contentOrNull == "true") {
        SimulatorRuntime.Availability.Ready
      } else {
        SimulatorRuntime.Availability.Unavailable(
          json?.get("code")?.jsonPrimitive?.contentOrNull ?: SimulatorRuntime.UNAVAILABLE_SIMULATOR,
          json?.get("reason")?.jsonPrimitive?.contentOrNull
            ?: "the simulator runner did not answer",
        )
      }
  }
}
