package ee.schimke.composeai.simulator.testing

import ee.schimke.composeai.simulator.launch.AppSimulatorApp
import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import ee.schimke.composeai.simulator.launch.AppSimulatorSession
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A session through the `android-simulator` CLI itself (`<cli> <apks> --control stdio <args>`), as
 * the Python client runs it: everything the CLI takes works, `--state` fixtures with their services
 * and peers, `--form-factor`, `--browser` and the rest, where [Simulator.start] launches the
 * simulator JVM directly and takes only what [AppSimulatorLaunch] has.
 *
 * Its [devices] and [apps] are those the CLI announces it launches (its `launch` event: `--pair`,
 * `--app`, `--install` and a fixture's `launch` alike), and [awaitReady] waits for each device's
 * first app, the one launched; a command names its device when there are two. Before that event
 * (and from a CLI that sends none) they are [AppSimulatorDevice.PHONE], with
 * [AppSimulatorDevice.WATCH] when `--pair` is given.
 *
 * [isRunning] and [pids] of an app follow the CLI's `started` (with the JVM's pid) and `exited`
 * events for its name: an app started on demand is not running until it starts, nor after it ends.
 * From a CLI that sends none, every app has the whole session's answer.
 */
public class CliSession(
  /** The command line: the CLI and its arguments; `--control stdio` is added. */
  command: List<String>,
  /** Where the CLI's stderr goes (the app's logcat, Robolectric's output); null keeps a tail. */
  stderr: File? = null,
  environment: Map<String, String> = emptyMap(),
  private val onEvent: (AppSimulatorDevice, JsonObject) -> Unit,
) : AppSimulatorSession {

  private val guessed: List<AppSimulatorDevice> =
    if (command.any { it == "--pair" || it.startsWith("--pair=") }) {
      listOf(AppSimulatorDevice.PHONE, AppSimulatorDevice.WATCH)
    } else listOf(AppSimulatorDevice.PHONE)

  /** The apps' control-channel names (`phone`, `watch`, `phone/<package>`), from `launch`. */
  @Volatile private var launched: List<String>? = null

  override val devices: List<AppSimulatorDevice>
    get() = launched?.map { deviceNamed(it.substringBefore('/')) }?.distinct() ?: guessed

  private val process: Process =
    ProcessBuilder(command + listOf("--control", "stdio"))
      .apply {
        environment().putAll(environment)
        if (stderr != null) {
          stderr.absoluteFile.parentFile?.mkdirs()
          redirectError(stderr)
        }
      }
      .start()

  private val writer = OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8)
  private val nextId = AtomicLong()
  private val pending = ConcurrentHashMap<Long, LinkedBlockingQueue<JsonObject>>()
  private val ready = ConcurrentHashMap<AppSimulatorDevice, String>()
  /** Each app's package, by the name its `ready` came from. */
  private val readyByName = ConcurrentHashMap<String, String>()
  /** The package on each device's screen: its first app, until another comes forward. */
  private val screen = ConcurrentHashMap<AppSimulatorDevice, String>()
  private val readyLock = Object()
  private val tail = ArrayDeque<String>()

  override val apps: List<AppSimulatorApp>
    get() =
      launched?.map { name ->
        val device = deviceNamed(name.substringBefore('/'))
        AppSimulatorApp(device, name.substringAfter('/', "").ifEmpty { readyByName[name] ?: "" })
      } ?: devices.map { AppSimulatorApp(it, ready[it] ?: "") }

  override val alive: Boolean
    get() = process.isAlive

  override fun isRunning(app: AppSimulatorApp): Boolean =
    app.device in devices && alive && (statesOf(app)?.any { it.running } ?: true)

  /**
   * An app's simulator JVM, by its control-channel name, as the CLI's `started` and `exited` events
   * tell: [pid] while [running].
   */
  private data class AppState(val running: Boolean, val pid: Long?)

  private val states = ConcurrentHashMap<String, AppState>()

  /**
   * The states of the JVMs that run [app], or null when the CLI sends no `started` / `exited` (then
   * the whole session answers for every app). An app's `:process` is `<device>/<process>`; an app
   * sharing its device `<device>/<package>`; else its device's own name, which is the device's
   * first app; a device's app with no package is every app of that device. A name with no `started`
   * yet (an app started on demand, which `launch` does not list, a process not yet asked for) has
   * not started.
   */
  private fun statesOf(app: AppSimulatorApp): List<AppState>? {
    if (states.isEmpty()) return null
    val notStarted = AppState(running = false, pid = null)
    val device = app.device.id
    app.process?.let {
      return listOf(states["$device/$it"] ?: notStarted)
    }
    val apps = launched.orEmpty()
    val named = "$device/${app.packageName}"
    if (app.packageName.isNotEmpty() && (named in apps || states.containsKey(named)))
      return listOf(states[named] ?: notStarted)
    if (device in apps || states.containsKey(device)) {
      // The device's own name is its first app: another package (one started on demand, which
      // `launch` does not list) has not started until its own name has.
      val first = readyByName[device]
      if (app.packageName.isNotEmpty() && first != null && first != app.packageName)
        return listOf(notStarted)
      return listOf(states[device] ?: notStarted)
    }
    // A package no app's name has, on a device whose apps are all `<device>/<package>`: one started
    // on demand, not yet started. The device itself (no package) is every JVM it has: the apps
    // `launch` listed and those started since, on demand.
    if (app.packageName.isNotEmpty()) return listOf(notStarted)
    return (apps + states.keys)
      .distinct()
      .filter { it.substringBefore('/') == device }
      .map { states[it] ?: notStarted }
      .ifEmpty { listOf(notStarted) }
  }

  override fun onScreen(device: AppSimulatorDevice): AppSimulatorApp =
    AppSimulatorApp(device, screen[device] ?: ready[device] ?: "")

  override fun awaitReady(timeoutMillis: Long): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMillis
    synchronized(readyLock) {
      while (!isReady()) {
        check(unsupported.isEmpty()) {
          "a CliSession drives the phone and the watch; this launch has ${unsupported.joinToString()}"
        }
        val left = deadline - System.currentTimeMillis()
        if (left <= 0 || !process.isAlive) return false
        (readyLock as Object).wait(minOf(left, 500))
      }
    }
    return true
  }

  // Each device's first app is the one launched; the others sharing it are installed and started
  // without an activity (`noLaunch`), so they send no `ready`.
  private fun isReady(): Boolean =
    launched?.let { names ->
      readyByName.keys.containsAll(names.distinctBy { it.substringBefore('/') })
    } ?: (ready.size >= guessed.size)

  // Only an [unsupported] launch has a device of another name, and it fails awaitReady.
  private fun deviceNamed(id: String): AppSimulatorDevice =
    AppSimulatorDevice.entries.firstOrNull { it.id == id } ?: AppSimulatorDevice.PHONE

  /** The launch's device names that are no [AppSimulatorDevice] (`watch-2`, `tablet`). */
  @Volatile private var unsupported: List<String> = emptyList()

  override fun command(
    device: AppSimulatorDevice,
    command: JsonObject,
    timeoutMillis: Long,
  ): JsonElement? {
    return send(command, if (devices.size > 1) device.id else null, timeoutMillis)
  }

  /** The `<device>/<package>` names events came from: the apps sharing a device. */
  private val appNames = ConcurrentHashMap.newKeySet<String>()

  private fun send(command: JsonObject, destination: String?, timeoutMillis: Long): JsonElement? {
    check(process.isAlive) { "the simulator exited (${process.exitValue()})" }
    val id = nextId.incrementAndGet()
    val replies = LinkedBlockingQueue<JsonObject>()
    pending[id] = replies
    try {
      val sent =
        JsonObject(
          command +
            ("id" to JsonPrimitive(id)) +
            (if (destination != null) mapOf("device" to JsonPrimitive(destination))
            else emptyMap()),
        )
      synchronized(writer) {
        writer.write(sent.toString())
        writer.write("\n")
        writer.flush()
      }
      val reply =
        replies.poll(timeoutMillis, TimeUnit.MILLISECONDS)
          ?: error("${command["cmd"]}: no answer in ${timeoutMillis}ms")
      if (reply["ok"]?.jsonPrimitive?.contentOrNull != "true") {
        error("${command["cmd"]}: ${reply["error"]?.jsonPrimitive?.contentOrNull ?: reply}")
      }
      replaced(destination, reply["result"] as? JsonObject)
      return reply["result"]
    } finally {
      pending.remove(id)
    }
  }

  /**
   * A `restart`, `update` or `reload` reply (its `reason` and the new app's `info`): the
   * replacement sends no `ready` of its own, so its package, another after an `update` to another
   * APK, is taken from here for the app the command went to.
   */
  private fun replaced(destination: String?, result: JsonObject?) {
    if (result == null || "reason" !in result) return
    val pkg = (result["info"] as? JsonObject)?.string("package") ?: return
    val name = destination ?: launched?.firstOrNull() ?: devices.first().id
    if (name.substringAfter('/', "").isNotEmpty()) return // `<device>/<package>` keeps its name
    val device = deviceNamed(name)
    synchronized(readyLock) {
      readyByName[name] = pkg
      ready[device] = pkg
    }
    screen[device] = pkg
  }

  override fun command(
    app: AppSimulatorApp,
    command: JsonObject,
    timeoutMillis: Long,
  ): JsonElement? {
    require(app.device in devices) { "no app $app in this session" }
    // Apps sharing a device are `<device>/<package>` on the control channel, which names each
    // event's app so; the device's own name goes to whichever app is on its screen.
    // An app's other process is `<device>/<process>`, which the CLI starts on demand when named.
    app.process?.let {
      return send(command, "${app.device.id}/$it", timeoutMillis)
    }
    val name = "${app.device.id}/${app.packageName}"
    if (app.packageName.isEmpty() || name !in appNames)
      return command(app.device, command, timeoutMillis)
    return send(command, name, timeoutMillis)
  }

  override fun pids(): List<Long> =
    listOf(process.pid()) + process.descendants().map { it.pid() }.toList()

  override fun pids(app: AppSimulatorApp): List<Long> =
    statesOf(app)?.flatMap { state ->
      val pid = state.pid?.takeIf { state.running } ?: return@flatMap emptyList()
      val handle = ProcessHandle.of(pid).orElse(null) ?: return@flatMap emptyList()
      listOf(pid) + handle.descendants().map { it.pid() }.toList()
    } ?: pids()

  override fun pause() {
    throw UnsupportedOperationException("a CLI session is not paused")
  }

  override fun resume(): Unit = Unit

  override fun stderrTail(device: AppSimulatorDevice): List<String> =
    synchronized(tail) { tail.toList() }

  override fun stderrTail(app: AppSimulatorApp): List<String> = stderrTail(app.device)

  override fun close() {
    if (process.isAlive) {
      runCatching {
        command(devices.first(), JsonObject(mapOf("cmd" to JsonPrimitive("quit"))), 10_000)
      }
      if (!process.waitFor(20, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroy() }
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
      }
    }
  }

  // Last of the class's initializers: the readers use all of the state above.
  init {
    daemon("cli-session-out") { read() }
    if (stderr == null) daemon("cli-session-err") { keepTail() }
  }

  private fun deviceOf(event: JsonObject): AppSimulatorDevice {
    // "phone/ee.schimke.cadence", or "watch", or nothing (one device).
    val name = event.string("device")?.substringBefore('/') ?: return devices.first()
    return devices.firstOrNull { it.id == name } ?: devices.first()
  }

  private fun read() {
    BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).useLines { lines
      ->
      for (raw in lines) {
        val line = raw.trim()
        if (!line.startsWith("{")) continue
        val message =
          runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
        if ("event" in message) {
          message.string("device")?.takeIf { '/' in it }?.let { appNames += it }
          if (message.string("event") == "launch") {
            val names =
              (message["apps"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
              }
            if (!names.isNullOrEmpty()) {
              appNames += names.filter { '/' in it }
              val ids = AppSimulatorDevice.entries.map { it.id }.toSet()
              synchronized(readyLock) {
                unsupported = names.map { it.substringBefore('/') }.distinct().filter { it !in ids }
                launched = names
                (readyLock as Object).notifyAll()
              }
            }
          }
          // Each app's simulator JVM starting and ending (`PairedLaunch`); a lone simulator's own
          // `exited` (it ended, a live session outliving it) names no device.
          when (message.string("event")) {
            "started" ->
              message.string("device")?.let { name ->
                states[name] =
                  AppState(
                    running = true,
                    pid = (message["pid"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
                  )
              }
            "exited" ->
              (message.string("device") ?: launched?.singleOrNull())?.let { name ->
                if (states.containsKey(name)) states[name] = AppState(running = false, pid = null)
              }
          }
          val device = deviceOf(message)
          if (message.string("event") == "ready") {
            // The CLI's `ready` carries `info()`'s fields at its top level.
            val pkg =
              message.string("package")
                ?: (message["info"] as? JsonObject)?.string("package").orEmpty()
            screen.putIfAbsent(device, pkg)
            synchronized(readyLock) {
              readyByName[message.string("device") ?: device.id] = pkg
              ready[device] = pkg
              (readyLock as Object).notifyAll()
            }
          }
          // As the CLI routes a device's commands (`LaunchTopology.Screens`): an app put on screen.
          if (
            message.string("event") == "foreground" &&
              (message["onScreen"] as? JsonPrimitive)?.booleanOrNull == true
          ) {
            val pkg =
              message.string("device")?.substringAfter('/', "")?.ifEmpty { null }
                ?: message.string("package")
            if (!pkg.isNullOrEmpty()) screen[device] = pkg
          }
          onEvent(device, message)
        } else {
          val id = (message["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: continue
          pending[id]?.add(message)
        }
      }
    }
    // The CLI exited: every waiting command hears so.
    val gone =
      JsonObject(
        mapOf(
          "ok" to JsonPrimitive(false),
          "error" to
            JsonPrimitive(
              "the simulator exited (${runCatching { process.waitFor() }.getOrNull()})",
            ),
        ),
      )
    pending.values.forEach { it.add(gone) }
    synchronized(readyLock) { (readyLock as Object).notifyAll() }
  }

  private fun keepTail() {
    BufferedReader(InputStreamReader(process.errorStream, StandardCharsets.UTF_8)).useLines { lines
      ->
      for (line in lines) {
        synchronized(tail) {
          tail.addLast(line)
          if (tail.size > 200) tail.removeFirst()
        }
      }
    }
  }

  private fun daemon(name: String, body: () -> Unit) {
    Thread(body, name).apply { isDaemon = true }.start()
  }
}
