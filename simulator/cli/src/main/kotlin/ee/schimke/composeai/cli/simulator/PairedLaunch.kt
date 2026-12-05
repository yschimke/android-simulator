package ee.schimke.composeai.cli.simulator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * `android-simulator --pair`: the phone's and the watch's simulators as one session. Without the
 * control channel both share the terminal and show their windows. With it, this process owns both
 * channels: a stdin command goes to the simulator its `"device"` names (the first, the phone, when
 * it names none), and each JSON line a simulator prints comes out with its `"device"` added, so one
 * client drives the pair. Every other line either simulator prints — its stderr (the app's logcat,
 * Robolectric, stack traces) and, without the control channel, its stdout — comes out prefixed with
 * its device, `[phone] ` or `[watch] `, so two interleaved logs stay readable. Either simulator
 * ending ends the other; closing stdin ends both.
 */
internal class PairedLaunch(
  /** One supervisor per device, the first (the phone) taking commands that name none. */
  private val devices: List<Pair<String, SimulatorSupervisor>>,
  private val control: Boolean,
  /**
   * Other names a command's `device` may use: a device for its first app, a package for its app.
   */
  private val aliases: Map<String, String> = emptyMap(),
  /** Where a command naming no device goes: the first simulator, or a name [aliases] routes. */
  private val primary: String = devices.first().first,
  /** Control command stream (defaults to stdin). */
  private val input: java.io.Reader = System.`in`.reader(Charsets.UTF_8),
  /** Outbound JSON-lines sink (defaults to stdout). */
  private val output: (String) -> Unit = Companion::emit,
  /**
   * Apps installed but not started (`--apps`), by name: each simulator is made and started the
   * first time something needs it ([ensure]), a command naming it or a call into it from another
   * app (the device bus's hub).
   */
  private val onDemand: Map<String, () -> SimulatorSupervisor> = emptyMap(),
  /** An on-demand app's simulator ended: it is started again when next needed. */
  private val onDemandEnded: (String) -> Unit = {},
  /** Optional observer called with every raw JSON command line read from [input]. */
  private val onCommandLine: ((String) -> Unit)? = null,
) {

  private val supervisors = java.util.concurrent.ConcurrentHashMap(devices.toMap())

  /** Completes with the exit code of the first simulator to end, which ends the session. */
  private val ended = java.util.concurrent.CompletableFuture<Int>()

  /**
   * The simulator named [name], started now if it is one of [onDemand]'s not yet running; null when
   * no app has that name.
   */
  fun ensure(name: String): SimulatorSupervisor? {
    supervisors[name]?.let {
      return it
    }
    val make = onDemand[name] ?: return null
    synchronized(this) {
      supervisors[name]?.let {
        return it
      }
      val supervisor =
        try {
          make().also {
            supervisors[name] = it
            if (!ended.isDone) {
              announce(name, it)
              it.start()
            }
          }
        } catch (e: Exception) {
          // Its conversion or JVM failed: what waits on it fails, and the next need retries.
          supervisors.remove(name)
          log("compose-preview android-simulator: cannot start $name: $e")
          onDemandEnded(name)
          return null
        }
      if (!ended.isDone) {
        // As an app's process dying leaves the device running: forgotten, and started again
        // the next time it is needed.
        java.util.concurrent.CompletableFuture.supplyAsync { supervisor.awaitExit() }
          .thenAccept { code ->
            // Under [ensure]'s lock: a replacement's `started` cannot come before this `exited`.
            synchronized(this@PairedLaunch) {
              supervisors.remove(name, supervisor)
              if (control) output(exitedEvent(name, code))
            }
            onDemandEnded(name)
          }
      }
      return supervisor
    }
  }

  /**
   * With the control channel, each JVM [supervisor] starts for [name] is a `started` event, and one
   * a failed restart leaves dead an `exited`.
   */
  private fun announce(name: String, supervisor: SimulatorSupervisor) {
    if (!control) return
    supervisor.onStarted = { pid -> output(startedEvent(name, pid)) }
    supervisor.onStopped = { code -> output(exitedEvent(name, code)) }
  }

  fun run(): Int {
    // Before any simulator starts: the apps this session runs, by their control-channel names, so a
    // client knows which `ready`s to wait for however the launch was put together (`--pair`,
    // `--app`, `--install`, a fixture's `launch`).
    if (control) output(launchEvent(devices.map { it.first }))
    devices.forEach { (name, supervisor) ->
      announce(name, supervisor)
      supervisor.start()
      java.util.concurrent.CompletableFuture.supplyAsync { supervisor.awaitExit() }
        .thenAccept {
          if (control) output(exitedEvent(name, it))
          ended.complete(it)
        }
    }
    val hook = Thread { supervisors.values.forEach { it.destroy() } }
    Runtime.getRuntime().addShutdownHook(hook)
    if (control) {
      daemon("paired-in") {
        java.io.BufferedReader(input).useLines { lines ->
          for (line in lines) {
            if (line.isBlank()) continue
            // A lone simulator takes every command, whatever device it names.
            val target =
              if (devices.size == 1 && onDemand.isEmpty()) devices.single().second
              else (deviceOf(line) ?: primary).let { ensure(it) ?: aliases[it]?.let(::ensure) }
            if (target == null) {
              val json = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(line)
                  as? kotlinx.serialization.json.JsonObject
              }
                .getOrNull()
              output(
                kotlinx.serialization.json
                  .buildJsonObject {
                    json?.get("id")?.let { put("id", it) }
                    put("ok", kotlinx.serialization.json.JsonPrimitive(false))
                    put(
                      "error",
                      kotlinx.serialization.json.JsonPrimitive(
                        "no device ${deviceOf(line)}; ${supervisors.keys} are running" +
                          (if (onDemand.isEmpty()) ""
                          else ", ${onDemand.keys - supervisors.keys} installed"),
                      ),
                    )
                  }
                  .toString(),
              )
              continue
            }
            onCommandLine?.invoke(line)
            target.submit(line)
          }
        }
        supervisors.values.forEach { it.close() }
      }
    }

    // The first simulator to end ends the pair.
    val exit = ended.get()
    supervisors.values.forEach { it.destroy() }
    try {
      Runtime.getRuntime().removeShutdownHook(hook)
    } catch (_: IllegalStateException) {
      // Shutdown already began.
    }
    // The last lines either simulator printed, its exit's stack trace among them.
    Thread.sleep(PUMP_DRAIN_MS)
    return exit
  }

  companion object {
    /** The `device` a control command names, or null. */
    internal fun deviceOf(line: String): String? = runCatching {
      (Json.parseToJsonElement(line) as? JsonObject)?.get("device")?.jsonPrimitive?.content
    }
      .getOrNull()

    private const val PUMP_DRAIN_MS = 500L

    /** `{"event":"launch","apps":[…]}`: the session's apps, by their names, in order. */
    fun launchEvent(names: List<String>): String =
      JsonObject(
          mapOf(
            "event" to JsonPrimitive("launch"),
            "apps" to kotlinx.serialization.json.JsonArray(names.map { JsonPrimitive(it) }),
          ),
        )
        .toString()

    /**
     * `{"event":"started","device":<name>,"pid":…}`: the app [name] names has a simulator JVM, its
     * first or one a restart put in place of the last.
     */
    fun startedEvent(name: String, pid: Long): String =
      JsonObject(
          mapOf(
            "event" to JsonPrimitive("started"),
            "device" to JsonPrimitive(name),
            "pid" to JsonPrimitive(pid),
          ),
        )
        .toString()

    /** `{"event":"exited","device":<name>,"code":…}`: the app [name] names is no longer running. */
    fun exitedEvent(name: String, code: Int): String =
      JsonObject(
          mapOf(
            "event" to JsonPrimitive("exited"),
            "device" to JsonPrimitive(name),
            "code" to JsonPrimitive(code),
          ),
        )
        .toString()

    /** A line for this process's stdout, whole even when both simulators print at once. */
    fun emit(line: String) {
      synchronized(System.out) {
        println(line)
        System.out.flush()
      }
    }

    /** A line for this process's stderr. */
    fun log(line: String) {
      synchronized(System.err) { System.err.println(line) }
    }

    /** A simulator's log line, prefixed with its device: `[watch] D/Tile: …`. */
    internal fun prefix(line: String, device: String): String = "[$device] $line"

    /**
     * [line] with `"device":<device>` added, when it is a JSON object; otherwise [prefix]ed: the
     * control channel's stdout carries only JSON, so anything else is stray output.
     */
    internal fun tag(line: String, device: String): String {
      val trimmed = line.trimStart()
      if (!trimmed.startsWith("{")) return prefix(line, device)
      val rest = trimmed.substring(1).trimStart()
      val separator = if (rest.startsWith("}")) "" else ","
      return "{\"device\":${JsonPrimitive(device)}$separator$rest"
    }

    private fun daemon(name: String, body: () -> Unit) =
      Thread(body, name).apply {
        isDaemon = true
        start()
      }
  }
}
