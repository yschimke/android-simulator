package ee.schimke.composeai.simulator.service

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** APKs and a runtime for the simulator's tests: no Android, no CLI, no JVM started. */
internal object SimulatorFixtures {
  /** A one-pixel PNG. */
  val PNG: ByteArray =
    Base64.getDecoder()
      .decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==",
      )

  fun phoneApk(pkg: String = "com.example.phone") = apk(pkg, watch = false)

  fun watchApk(pkg: String = "com.example.watch") = apk(pkg, watch = true)

  /**
   * A zip entry at a fixed time, so two [apk] calls give the same bytes: an entry's time is the
   * clock's otherwise, and a test that compares an upload with a later [apk] failed whenever the
   * two fell in different two-second zip time slots.
   */
  private fun entry(name: String) = ZipEntry(name).apply { time = 315_532_800_000L }

  /**
   * An APK with [extra] empty entries alongside, such as a `lib/x86_64/libflutter.so` that marks a
   * Flutter app for [SimulatorAppRegistry.frameworkOf].
   */
  fun apk(
    pkg: String,
    watch: Boolean,
    dex: Boolean = true,
    extra: List<String> = emptyList(),
  ): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      zip.putNextEntry(entry("AndroidManifest.xml"))
      zip.write(
        binaryManifest(
          pkg,
          if (watch) "android.hardware.type.watch" else "android.intent.action.MAIN",
          "android.intent.category.LAUNCHER",
        ),
      )
      zip.closeEntry()
      if (dex) {
        zip.putNextEntry(entry("classes.dex"))
        zip.write("dex\n035\u0000".toByteArray())
        zip.closeEntry()
      }
      for (name in extra) {
        zip.putNextEntry(entry(name))
        zip.closeEntry()
      }
    }
    return out.toByteArray()
  }

  /**
   * A binary AXML manifest whose root names [packageName] and whose string pool holds each [extra].
   */
  fun binaryManifest(packageName: String, vararg extra: String): ByteArray {
    val strings = listOf("manifest", "package", packageName) + extra
    val encoded = strings.map { s ->
      val utf8 = s.toByteArray(Charsets.UTF_8)
      byteArrayOf(s.length.toByte(), utf8.size.toByte()) + utf8 + byteArrayOf(0)
    }
    val headerSize = 28
    val offsetsSize = strings.size * 4
    var dataSize = 0
    val offsets = IntArray(strings.size)
    for (i in encoded.indices) {
      offsets[i] = dataSize
      dataSize += encoded[i].size
    }
    val padded = (dataSize + 3) and 3.inv()
    val poolSize = headerSize + offsetsSize + padded
    val elemSize = 16 + 40
    val total = 8 + poolSize + elemSize
    val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
    buf.putShort(0x0003).putShort(8).putInt(total)
    buf.putShort(0x0001).putShort(headerSize.toShort()).putInt(poolSize)
    buf.putInt(strings.size).putInt(0).putInt(0x100).putInt(headerSize + offsetsSize).putInt(0)
    offsets.forEach { buf.putInt(it) }
    encoded.forEach { buf.put(it) }
    repeat(padded - dataSize) { buf.put(0) }
    buf.putShort(0x0102).putShort(16).putInt(elemSize)
    buf.putInt(1).putInt(-1).putInt(-1).putInt(0)
    buf.putShort(20).putShort(20).putShort(1).putShort(0).putShort(0).putShort(0)
    buf.putInt(-1).putInt(1).putInt(2).putShort(8).put(0).put(0x03).putInt(2)
    return buf.array()
  }
}

/**
 * A runtime that boots instantly: each device reports `ready`, `screenshot` answers a one-pixel PNG
 * of [width]×[height], and every command is recorded in [commands].
 */
internal class FakeSimulatorRuntime(
  var availability: SimulatorRuntime.Availability = SimulatorRuntime.Availability.Ready,
  private val roots: List<String> = listOf("/srv/simulator"),
) : SimulatorRuntime {
  data class Sent(val sessionId: String, val device: SimulatorDevice, val command: JsonObject)

  val launches = CopyOnWriteArrayList<SimulatorLaunch>()
  val commands = CopyOnWriteArrayList<Sent>()
  val processes = CopyOnWriteArrayList<Process>()
  /** An answer to give instead of the default, by command name. */
  val answers = java.util.concurrent.ConcurrentHashMap<String, JsonElement>()
  @Volatile var onAudio: ((SimulatorDevice, JsonObject) -> JsonObject?)? = null
  var bootEvents: Boolean = true
  /** Why this runtime has no adb devices; null when it has. */
  @Volatile var adbReason: String? = null

  override fun adbUnavailableReason(): String? = adbReason

  /** What [backends] offers beside the simulator. */
  @Volatile var others: List<SimulatorBackendV1> = emptyList()

  override fun backends(): List<SimulatorBackendV1> = others

  /** A backend like apksim, that answers little: its `ready` says so ([readyEvent]). */
  val apksim =
    SimulatorBackendV1("apksim", "apksim", "No network", listOf("phone", "watch"), sdk = 37)

  private fun readyEvent(launch: SimulatorLaunch): JsonObject = buildJsonObject {
    put("event", "ready")
    if (launch.backend != null) {
      put(
        "capabilities",
        kotlinx.serialization.json.Json.parseToJsonElement(
          """{"commands":["info","logcat","screenshot","tap","touch","location"],"limits":["one app"]}""",
        ),
      )
    }
  }

  /** Launches that fail to start at all, as a runtime that throws. */
  @Volatile var failsToStart: (SimulatorLaunch) -> Boolean = { false }
  /** What [sdks] offers. */
  var levels: List<Int> = listOf(36, 35, 34)
  /** What [runtimeStatus] reports; null by default. */
  var runtimeInfo: SimulatorRuntimeStatusV1? = null
  /** Why a deferred device fails to start, or null to start it. */
  @Volatile var deviceStartFailure: String? = null
  /** Each device's screen as PNG bytes, in place of the one-pixel PNG. */
  @Volatile var screens: ((SimulatorDevice) -> ByteArray)? = null
  /**
   * Another of a device's displays (its glasses), by display id, as PNG bytes; null for its own.
   */
  @Volatile var displayScreens: ((SimulatorDevice, Int) -> ByteArray?)? = null
  /** Commands the simulator refuses, by name, with its message. */
  val failing = java.util.concurrent.ConcurrentHashMap<String, String>()

  inner class Process(
    val launch: SimulatorLaunch,
    val onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ) : SimulatorProcess {
    @Volatile var closed = false
    @Volatile var paused = false
    /** How it ended, as [SimulatorProcess.death] reports it; set before [closed]. */
    @Volatile var death: ee.schimke.composeai.simulator.launch.ProcessDeath? = null

    override fun death() = death

    val pauseCount = java.util.concurrent.atomic.AtomicInteger()

    override val alive: Boolean
      get() = !closed

    override fun command(
      device: SimulatorDevice,
      command: JsonObject,
      timeoutMillis: Long,
    ): JsonElement? {
      if (closed) throw SimulatorCommandException("closed")
      check(!paused) { "a command reached a frozen simulator" }
      commands += Sent(launch.sessionId, device, command)
      val cmd = (command["cmd"] as JsonPrimitive).content
      failing[cmd]?.let { throw SimulatorCommandException(it) }
      if (cmd == "audio") {
        onAudio?.invoke(device, command)?.let {
          return it
        }
      }
      answers[cmd]?.let {
        return it
      }
      val display = (command["display"] as? JsonPrimitive)?.content?.toIntOrNull()
      val other = display?.let { displayScreens?.invoke(device, it) }
      if (cmd == "screenshot" && other != null) {
        val image = javax.imageio.ImageIO.read(other.inputStream())
        return buildJsonObject {
          put("png", Base64.getEncoder().encodeToString(other))
          put("width", image.width)
          put("height", image.height)
        }
      }
      return when (cmd) {
        "screenshot" ->
          buildJsonObject {
            put(
              "png",
              Base64.getEncoder().encodeToString(screens?.invoke(device) ?: SimulatorFixtures.PNG),
            )
            put("width", if (device == SimulatorDevice.WATCH) 454 else 540)
            put("height", if (device == SimulatorDevice.WATCH) 454 else 960)
            put("path", "/srv/simulator/state/shot.png")
          }
        "savedState" ->
          buildJsonObject {
            put("activity", "com.example.${device.id}.MainActivity")
            put("savedState", "c3RhdGU=")
          }
        "info" ->
          buildJsonObject {
            put("round", device == SimulatorDevice.WATCH)
            put("package", "com.example.${device.id}")
            put("apk", "/srv/simulator/apps/x.apk")
          }
        else -> buildJsonObject { put("done", cmd) }
      }
    }

    fun emit(device: SimulatorDevice, event: JsonObject) = onEvent(device, event)

    /** The device's end of each adb connection made to it. */
    val adb = LinkedBlockingQueue<SocketChannel>()

    override fun connectAdb(): SocketChannel {
      if (!launch.adb) return super.connectAdb()
      ServerSocketChannel.open().use { server ->
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        val host = SocketChannel.open(server.localAddress)
        adb += server.accept()
        return host
      }
    }

    /** The deferred devices started, in order. */
    val started = CopyOnWriteArrayList<SimulatorDevice>()
    /** The setup each started device was given, if any. */
    val startSetups =
      java.util.concurrent.ConcurrentHashMap<SimulatorDevice, SimulatorDeviceSetup>()

    override fun startDevice(device: SimulatorDevice, setup: SimulatorDeviceSetup?) {
      setup?.let { startSetups[device] = it }
      deviceStartFailure?.let { throw SimulatorCommandException(it) }
      started += device
      if (bootEvents) emit(device, buildJsonObject { put("event", "ready") })
    }

    override fun stderrTail(): List<String> = listOf("boom at /srv/simulator/state/log")

    override fun pids(): List<Long> = listOf(4242L)

    override fun pause() {
      paused = true
      pauseCount.incrementAndGet()
    }

    override fun resume() {
      paused = false
    }

    fun ready() = (launch.mode.devices - launch.deferred).forEach { emit(it, readyEvent(launch)) }

    override fun close() {
      closed = true
    }
  }

  override fun availability() = availability

  override fun hostRoots(): List<String> = roots

  override fun sdks(): List<Int> = levels

  override fun runtimeStatus(): SimulatorRuntimeStatusV1? = runtimeInfo

  override fun start(
    launch: SimulatorLaunch,
    onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ): SimulatorProcess {
    launches += launch
    if (failsToStart(launch)) error("this launch does not start")
    val process = Process(launch, onEvent)
    processes += process
    if (bootEvents) {
      for (device in launch.mode.devices - launch.deferred) {
        onEvent(device, readyEvent(launch))
      }
    }
    return process
  }
}
