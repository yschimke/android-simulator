package ee.schimke.composeai.cli.simulator

import java.io.BufferedReader
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `android-simulator apksim-bridge <apk> [--profile NAME] [--instance NAME] [--fresh]
 * [--headless]`: runs the APK in the Android CLI's experimental `android apksim` (droidsim: the
 * real AOSP framework on a host ART, no Robolectric) and speaks this simulator's JSON-lines control
 * protocol on stdio, so the MCP tools and `--control stdio` clients drive it as they drive the
 * Robolectric simulator.
 *
 * A prototype: it translates the commands apksim's own CLI offers (`screenshot`, `input`, `ctl`,
 * `am`, `logcat`) and answers every other command with an error naming the backend. The app's log
 * goes to stderr, where `simulator_logs` reads it. Commands go over the engine's control socket
 * ([ApksimControl], a few milliseconds each) and fall back to one `android apksim` invocation each
 * (about half a second) when the socket is missing, cannot be reached or [controlSocket] is null.
 */
internal class ApksimBridge(
  private val apk: File,
  private val instance: String,
  private val launchFlags: List<String>,
  private val cli: ApksimCli = ApksimCli.fromEnvironment(),
  /** The engine's control socket; null sends every command through [cli]. */
  controlSocket: File? = ApksimControl.socketOf(instance),
  private val out: PrintStream = System.out,
  private val err: PrintStream = System.err,
  /** What the app exiting does: the bridge exits with it, as the simulator's JVM would. */
  private val onAppExit: (Int) -> Unit = { exitProcess(it) },
  /**
   * The app ending (its last activity finished, a crash) leaves the bridge running, as a supervised
   * simulator does, so `restart` can start it again; `quit` ends the bridge.
   */
  private val keepAlive: Boolean = false,
  /**
   * The app finishing (Back from its first screen) starts it again, its data kept: there is no home
   * screen to go to. One that finishes as soon as it has started, or crashes, ends as without this.
   */
  private val relaunch: Boolean = false,
  /** An app that finishes sooner than this after starting would only do so again. */
  private val relaunchAfterMs: Long = 2_000,
) {
  private val json = Json { ignoreUnknownKeys = true }
  @Volatile private var app: Process? = null
  @Volatile private var component: String? = null
  @Volatile private var idle = CompletableFuture<JsonObject>()
  /** Why the app is not running, once it ended by itself (with [keepAlive]). */
  @Volatile private var ended: String? = null
  /** Guards [app] and [ended] together: an old app's exit must not touch its replacement's. */
  private val lifecycle = Any()
  private val startup = linkedMapOf<String, JsonPrimitive>()
  private val profileInfo = linkedMapOf<String, JsonPrimitive>()
  private val control = controlSocket?.let(::ApksimControl)
  @Volatile private var socketFailed = false
  /** An accepted `quit` ends the app for good: [relaunch] is for one that finished by itself. */
  @Volatile private var quitting = false
  /** Held by a request, and by a [relaunch] throughout, so neither sees the other's half. */
  private val turn = ReentrantLock(/* fair= */ true)
  private val log = ApksimLog()

  /** Runs until stdin closes or the app exits; returns the exit status for the process. */
  fun run(input: BufferedReader): Int {
    val version = cli.run(listOf("version"), VERSION_TIMEOUT_MS)
    if (version.exit != 0) {
      err.println(
        "apksim-bridge: `android apksim` is not available (exit ${version.exit}). It needs the " +
          "Android CLI (`android`, 1.1 or later) on macOS arm64 or Linux x86_64.\n${version.stderr}",
      )
      return EXIT_NOT_STARTED
    }
    val engine = version.stdoutText().lineSequence().firstOrNull { it.isNotBlank() }?.trim()
    val ready =
      try {
        launch(fresh = "--fresh" in launchFlags)
      } catch (e: Exception) {
        err.println("apksim-bridge: ${e.message}")
        return EXIT_NOT_STARTED
      }
    emit(
      JsonObject(
        ready +
          buildJsonObject {
            put("event", "ready")
            put("backend", "apksim")
            engine?.let { put("engine", it) }
            put("instance", instance)
            put("transport", transport())
            put("capabilities", capabilities())
          }
            .toMap(),
      ),
    )
    input.lineSequence().forEach { line ->
      if (line.isBlank()) return@forEach
      val request = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
      if (request == null) {
        err.println("apksim-bridge: not a JSON object: $line")
        return@forEach
      }
      val answer = turn.withLock { reply(request) }
      emit(answer)
      // With keepAlive, an accepted `quit` ends the bridge too (a refused one ends nothing).
      val accepted = (answer["ok"] as? JsonPrimitive)?.booleanOrNull == true
      if (keepAlive && accepted && request.string("cmd") == "quit") return finish()
    }
    return finish()
  }

  /**
   * What this backend answers, for a client to offer only that: the commands mapped here whose
   * apksim command the running engine lists in its own `help`, so an older or newer Android CLI is
   * described as it is, and what the app finds missing on it. An engine that does not say is taken
   * to have them all.
   */
  private fun capabilities(): JsonObject {
    val help = runCatching {
      ctl("help")
    }
      .getOrNull()
      ?.takeIf { it.exit == 0 }
      ?.stdoutText()
      .orEmpty()
    return ApksimCapabilities.of(help, FIELDS.keys)
  }

  private fun finish(): Int {
    quitting = true
    app?.let(::stop)
    control?.close()
    return 0
  }

  /**
   * Starts the app in [instance] (`--fresh` wipes its data first) and waits for apksim to say it is
   * idle: the `ready` information. Its ending is reported as an `exit` event and, without
   * [keepAlive], ends the bridge, unless a `restart` replaced it first.
   */
  private fun launch(fresh: Boolean): JsonObject {
    val flags = launchFlags.filter { it != "--fresh" } + if (fresh) listOf("--fresh") else listOf()
    val ready = CompletableFuture<JsonObject>()
    idle = ready
    lastShot = null // A new engine counts its frames from nothing.
    component = null
    startup.clear()
    val process = cli.start(listOf(apk.absolutePath, "--instance", instance) + flags)
    synchronized(lifecycle) {
      app = process
      ended = null
    }
    thread(isDaemon = true, name = "apksim-$instance-output") {
      process.inputStream.bufferedReader().useLines { lines -> lines.forEach(::onAppLine) }
      val code = process.waitFor()
      ready.completeExceptionally(IllegalStateException("apksim exited ($code)"))
    }
    val info =
      try {
        ready.get(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      } catch (e: Exception) {
        val code = if (process.waitFor(2, TimeUnit.SECONDS)) process.exitValue() else null
        val why = "the app did not become idle: ${exitReason(code)}"
        // Stopped, as an app that ended is: commands are refused and `quit` ends the bridge.
        synchronized(lifecycle) {
          app = null
          ended = why
        }
        stop(process)
        throw IllegalStateException(why)
      }
    // The app ending (its last activity finished, a crash, an ANR) ends the bridge, as the
    // simulator's JVM ending does; with keepAlive it waits for a restart.
    val startedAt = System.nanoTime()
    thread(isDaemon = true, name = "apksim-$instance-exit") {
      var code = process.waitFor()
      var reason = exitReason(code)
      val ranMs = (System.nanoTime() - startedAt) / 1_000_000
      val again = relaunch && !quitting && code == 0 && ranMs >= relaunchAfterMs
      if (again && startAgain(process)) return@thread
      synchronized(lifecycle) {
        val failed =
          if (again && app == null) ended else null // Nothing runs: this exit is the end.
        if (failed != null) {
          code = EXIT_NOT_STARTED
          reason = "it finished and could not start again: $failed"
        } else if (app !== process) return@thread // Replaced by a restart.
        emit(
          buildJsonObject {
            put("event", "exit")
            put("code", code)
            put("reason", reason)
          },
        )
        out.flush()
        err.flush()
        if (keepAlive) {
          ended = "exit $code: $reason"
          return@thread
        }
      }
      onAppExit(code)
    }
    return info
  }

  /** Starts the app again after [finished], unless a `restart` already has; false if it cannot. */
  private fun startAgain(finished: Process): Boolean = turn.withLock {
    synchronized(lifecycle) { if (app !== finished) return true }
    err.println("apksim-bridge: the app finished; starting it again")
    runCatching { restart(buildJsonObject { put("settle", false) }) }
      .onFailure { err.println("apksim-bridge: ${it.message}") }
      .isSuccess
  }

  /**
   * `restart`: the app again in the same apksim instance, keeping its data unless `keepData` is
   * false (or `clearData` true), then, unless `settle` is false, waiting for its screen to come to
   * rest. The answer has the shape of the supervisor's ([SimulatorSupervisor.restart]).
   */
  private fun restart(request: JsonObject): JsonObject {
    val keepData = request.boolean("keepData") ?: (request.boolean("clearData") != true)
    val settle = request.boolean("settle") != false
    val start = System.nanoTime()
    fun since(t: Long) = (System.nanoTime() - t) / 1_000_000
    // Its exit is this restart's, not the app's: retired before it is stopped.
    val old =
      synchronized(lifecycle) {
        app.also {
          app = null
          ended = null
        }
      }
    old?.let(::stop)
    control?.close()
    socketFailed = false
    val stopMs = since(start)
    val spawn = System.nanoTime()
    val ready = launch(fresh = !keepData)
    val startMs = since(spawn)
    val settled =
      if (settle) {
        runCatching { waitStill(buildJsonObject { put("until", "still") }) }
          .getOrElse {
            buildJsonObject {
              put("still", false)
              put("error", it.message ?: "$it")
            }
          }
      } else null
    emit(
      buildJsonObject {
        put("event", "restarted")
        put("reason", "restart")
        put("totalMs", since(start))
      },
    )
    return buildJsonObject {
      put("reason", "restart")
      put("keptData", keepData)
      put("stopMs", stopMs)
      put("startMs", startMs)
      settled?.let { put("settle", it) }
      put("totalMs", since(start))
      ready["startup"]?.let { put("startup", it) }
      put("info", JsonObject(ready.filterKeys { it != "startup" }))
    }
  }

  /** The reply to one request: `{"id", "ok": true, "result"}` or `{"id", "ok": false, "error"}`. */
  internal fun reply(request: JsonObject): JsonObject {
    val id = request["id"]
    val result = runCatching {
      handle(request)
    }
      .fold(
        onSuccess = {
          buildJsonObject {
            put("ok", true)
            put("result", it)
          }
        },
        onFailure = {
          buildJsonObject {
            put("ok", false)
            put("error", it.message ?: "$it")
          }
        },
      )
    return if (id == null) result else JsonObject(mapOf("id" to id) + result)
  }

  private fun handle(request: JsonObject): JsonObject {
    val cmd = request.string("cmd") ?: throw IllegalArgumentException("`cmd` is required")
    checkFields(cmd, request)
    ended?.let { why ->
      if (cmd != "restart" && cmd != "ping" && cmd != "quit") {
        throw IllegalStateException("the app is not running ($why); restart it")
      }
    }
    return when (cmd) {
      "ping" -> buildJsonObject { put("pong", true) }
      // A supervisor's restart that keeps the app's data asks for a copy first. apksim keeps the
      // data in its named instance across a restart, so there is nothing to copy: saying so lets
      // the restart go on without `--fresh` (see AndroidSimulatorCommand.superviseApksim).
      "wait" -> waitStill(request)
      "snapshotData" -> snapshotData(request)
      "info" -> info()
      "screenshot" -> screenshot(request)
      "hierarchy" -> hierarchy(request)
      "find" -> find(request)
      "tap" -> tap(request)
      "touch" -> touch(request)
      "scroll" -> scroll(request)
      "longPress" -> longPress(request)
      "swipe" -> swipe(request)
      "key" -> key(request)
      "back" -> text(ctl("back")).let { buildJsonObject { put("via", it) } }
      "text" -> typeText(request)
      "rotate" -> rotate(request)
      "resize" -> resize(request)
      "display" -> display()
      "uimode" -> uimode(request)
      "location" -> location(request)
      "startActivity" -> am(listOf("start", "-W") + intentArgs(request, ::packageName))
      "broadcast" -> am(listOf("broadcast") + intentArgs(request, ::packageName))
      "forceStop" -> am(listOf("force-stop", packageName()))
      "logcat" -> logcat(request)
      "quit" ->
        if (ended != null) buildJsonObject { put("quit", "the app had ended; the bridge ends") }
        else {
          quitting = true
          runCatching { text(ctl("quit")) }
            .onFailure { quitting = false }
            .getOrThrow()
            .let { buildJsonObject { put("quit", it) } }
        }
      "restart" -> restart(request)
      // An escape hatch for what is not mapped yet: `{"cmd":"apksim","args":["dumpsys","window"]}`.
      "apksim" -> {
        val args =
          (request["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: throw IllegalArgumentException("apksim: `args` (an array of strings) is required")
        val run = cli.run(args, COMMAND_TIMEOUT_MS)
        buildJsonObject {
          put("exit", run.exit)
          put("stdout", run.stdoutText())
          if (run.stderr.isNotBlank()) put("stderr", run.stderr)
        }
      }
      else ->
        throw IllegalArgumentException(
          "unknown command: $cmd (the apksim backend supports ${SUPPORTED.joinToString(", ")}; " +
            "{\"cmd\":\"apksim\",\"args\":[...]} runs any `android apksim` subcommand)",
        )
    }
  }

  private fun info(): JsonObject {
    val windows = ctlJson("windows")
    val display = displayOf(windows)
    return buildJsonObject {
      put("backend", "apksim")
      put("transport", transport())
      put("package", packageName())
      component?.let { put("activity", it) }
      put("sdk", APKSIM_SDK)
      display?.let { d ->
        d["width"]?.let { put("width", it) }
        d["height"]?.let { put("height", it) }
        put("display", d)
      }
      put("windows", windows["windows"] ?: JsonArray(emptyList()))
    }
  }

  /**
   * `wait until still`: screenshots until the screen has not changed for `quietMs` (and at least
   * two in a row match), or `ms` passes, with the simulator's defaults. A screenshot over the
   * control socket takes about 0.1 s; through the CLI, about half a second, settling more coarsely.
   */
  private fun waitStill(request: JsonObject): JsonObject {
    // A plain wait: `ms` of real time.
    if ("until" !in request) {
      val ms = request.number("ms")?.toLong()
      require(ms != null && ms >= 0) { "wait: `ms` or `until: still` is required" }
      Thread.sleep(ms)
      return buildJsonObject { put("waitedMs", ms) }
    }
    require(request.string("until") == "still") { "the apksim backend waits only `until: still`" }
    val quietMs = request.number("quietMs")?.toLong() ?: STILL_QUIET_MS
    val timeoutMs =
      (request.number("ms") ?: request.number("settleMs"))?.toLong() ?: STILL_TIMEOUT_MS
    val start = System.nanoTime()
    fun elapsedMs() = (System.nanoTime() - start) / 1_000_000
    run {
      fun shot(): ByteArray = screenshotBytes()
      var last = shot()
      var changedAt = elapsedMs()
      var still = false
      while (elapsedMs() < timeoutMs) {
        Thread.sleep(STILL_POLL_MS)
        val next = shot()
        if (!next.contentEquals(last)) {
          last = next
          changedAt = elapsedMs()
        } else if (elapsedMs() - changedAt >= quietMs) {
          still = true
          break
        }
      }
      return buildJsonObject {
        put("still", still)
        put("waitedMs", elapsedMs())
      }
    }
  }

  /**
   * A supervisor's keep-data restart asks for a copy of the app's data first. apksim keeps it in
   * the named instance across a restart, so nothing is copied: a marker naming the instance goes
   * into `to`, and the next start reuses the instance only when it finds it (see
   * [keepsInstanceData]).
   */
  private fun snapshotData(request: JsonObject): JsonObject {
    request.string("to")?.let { File(it, KEPT_MARKER).writeText(instance) }
    return buildJsonObject { put("files", "kept in apksim instance $instance") }
  }

  private fun screenshot(request: JsonObject): JsonObject {
    val path = request.string("path")?.let(::File)
    val known = request.string("ifNoneMatch")
    // Read before the PNG: a frame drawn while it is made then counts as a later one.
    val frame = frameCounters()
    lastShot?.let { last ->
      if (known == last.digest && frame != null && frame == last.frame) return unchanged(known)
    }
    val bytes = screenshotBytes()
    val digest = sha256(bytes)
    lastShot = Shot(digest, frame)
    if (known == digest) return unchanged(digest)
    path?.writeBytes(bytes)
    val (width, height) = pngSize(bytes)
    return buildJsonObject {
      put("width", width)
      put("height", height)
      put("digest", digest)
      // PNG whatever `format` asked for, and saying so: apksim makes no other.
      put("codec", "png")
      if (path != null) put("path", path.absolutePath)
      else put("png", Base64.getEncoder().encodeToString(bytes))
    }
  }

  /** The last screenshot's digest, and the compositor's counters when it was taken. */
  private class Shot(val digest: String, val frame: String?)

  @Volatile private var lastShot: Shot? = null

  private fun unchanged(digest: String): JsonObject = buildJsonObject {
    put("unchanged", true)
    put("digest", digest)
  }

  /**
   * How many buffers and transactions the compositor has taken (`gpu`), which move whenever the
   * screen may have: under a millisecond to read, against about 0.1 s for a PNG. Null when this
   * engine does not count them, or only the slower CLI could be asked.
   */
  private fun frameCounters(): String? {
    if (transport() != "socket") return null
    val line = runCatching { ctl("gpu") }.getOrNull()?.takeIf { it.exit == 0 } ?: return null
    return FRAME_COUNTERS.findAll(line.stdoutText())
      .map { it.value }
      .toList()
      .takeIf { it.size == 2 }
      ?.joinToString(" ")
  }

  /** A PNG of the screen: apksim's socket answers with the bytes, the CLI writes a file. */
  private fun screenshotBytes(): ByteArray =
    checked(
        send("screenshot") {
          val target = Files.createTempFile("apksim-", ".png").toFile()
          try {
            val run =
              cli.run(listOf("screenshot", "--instance", instance, target.path), COMMAND_TIMEOUT_MS)
            if (run.exit != 0) run else ApksimCli.Run(0, target.readBytes(), run.stderr)
          } finally {
            target.delete()
          }
        },
      )
      .stdout

  private fun hierarchy(request: JsonObject): JsonObject {
    val nodes = nodes()
    val result = buildJsonObject { put("nodes", JsonArray(nodes.map(Node::toJson))) }
    request.string("path")?.let {
      File(it).writeText(result.toString())
      return buildJsonObject {
        put("path", File(it).absolutePath)
        put("count", nodes.size)
      }
    }
    return result
  }

  private fun find(request: JsonObject): JsonObject {
    val matches = nodes().filter { it.matches(selectorOf(request)) }
    return buildJsonObject {
      put("count", matches.size)
      put("nodes", JsonArray(matches.map(Node::toJson)))
    }
  }

  private fun tap(request: JsonObject): JsonObject {
    val (x, y, node) = point(request)
    val output = text(input(listOf("tap", "$x", "$y")))
    return buildJsonObject {
      put("x", x)
      put("y", y)
      node?.let { put("node", it.toJson()) }
      put("input", output)
    }
  }

  /**
   * One step of a finger: `down`, `move`, `up` or `cancel`, at the time it arrives. A move's
   * `history` is not replayed: apksim stamps events itself, so only where the finger is now counts.
   */
  private fun touch(request: JsonObject): JsonObject {
    val action = request.string("action")
    require(action == null || action !in setOf("pointerDown", "pointerUp")) {
      "touch: the apksim backend has one finger"
    }
    require(action in TOUCH_ACTIONS) { "touch: `action` is ${TOUCH_ACTIONS.joinToString()}" }
    val finger = (request["pointers"] as? JsonArray)?.firstOrNull() as? JsonObject ?: request
    val x = finger.number("x")?.toInt()
    val y = finger.number("y")?.toInt()
    require(x != null && y != null) { "touch: `x` and `y` are required" }
    return buildJsonObject { put("input", text(input(listOf(action!!, "$x", "$y")))) }
  }

  /** A mouse wheel at a point: apksim's amounts are the control channel's (up is positive). */
  private fun scroll(request: JsonObject): JsonObject {
    val x = request.number("x")
    val y = request.number("y")
    require(x != null && y != null) { "scroll: `x` and `y` are required" }
    val amounts = listOf(request.number("vscroll") ?: 0.0, request.number("hscroll") ?: 0.0)
    val line = listOf("scroll", "${x.toInt()}", "${y.toInt()}") + amounts.map { "$it" }
    return buildJsonObject { put("input", text(input(line))) }
  }

  private fun longPress(request: JsonObject): JsonObject {
    val (x, y, node) = point(request)
    val holdMs = request.int("durationMs") ?: LONG_PRESS_MS
    checked(input(listOf("down", "$x", "$y")))
    Thread.sleep(holdMs.toLong())
    checked(input(listOf("up", "$x", "$y")))
    return buildJsonObject {
      put("x", x)
      put("y", y)
      put("durationMs", holdMs)
      node?.let { put("node", it.toJson()) }
    }
  }

  private fun swipe(request: JsonObject): JsonObject {
    val coords =
      listOf("x1", "y1", "x2", "y2").map { key ->
        request.number(key)?.toInt() ?: throw IllegalArgumentException("swipe: `$key` is required")
      }
    val duration = request.int("durationMs") ?: SWIPE_MS
    val holdMs = request.number("holdMs")?.toLong() ?: 0L
    require(holdMs >= 0) { "swipe: `holdMs` is not negative" }
    val steps = request.int("steps")
    require(steps == null || steps > 0) { "swipe: `steps` is positive" }
    if (holdMs > 0 || steps != null) return drag(coords, holdMs, duration, steps ?: DRAG_STEPS)
    val output = text(input(listOf("swipe") + coords.map(Int::toString) + "$duration"))
    return buildJsonObject {
      put("durationMs", duration)
      put("input", output)
    }
  }

  /**
   * A swipe that holds its first point for [holdMs] before moving, as `Session.swipe` does to start
   * a drag: `down`, a pause, `steps` `move`s ([DRAG_STEPS] by default) and `up`, the moves paced
   * evenly over [duration] so the gesture's velocity is the one asked for (through the CLI, each
   * step's own half second can make it slower). A step that fails cancels the gesture.
   */
  private fun drag(coords: List<Int>, holdMs: Long, duration: Int, steps: Int): JsonObject {
    val (x1, y1, x2, y2) = coords
    text(input(listOf("down", "$x1", "$y1")))
    try {
      if (holdMs > 0) Thread.sleep(holdMs)
      val start = System.nanoTime()
      for (step in 1..steps) {
        // Step `step` is due `step / steps` of the way through the duration.
        val dueMs = duration.toLong() * step / steps
        val waitMs = dueMs - (System.nanoTime() - start) / 1_000_000
        if (waitMs > 0) Thread.sleep(waitMs)
        val x = x1 + (x2 - x1) * step / steps
        val y = y1 + (y2 - y1) * step / steps
        text(input(listOf("move", "$x", "$y")))
      }
      text(input(listOf("up", "$x2", "$y2")))
    } catch (e: Exception) {
      runCatching { input(listOf("cancel", "$x1", "$y1")) }
      throw e
    }
    return buildJsonObject {
      put("durationMs", duration)
      put("holdMs", holdMs)
      put("steps", steps)
    }
  }

  private fun key(request: JsonObject): JsonObject {
    val keys =
      when (val key = request["key"]) {
        is JsonArray -> key.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(key.contentOrNull)
        else -> emptyList()
      }
    require(keys.isNotEmpty()) { "key: `key` is required" }
    if (request.boolean("longPress") == true) {
      // Held as a finger holds a key: down (repeating), the long-press timeout, then up.
      for (key in keys.map(::keySpec)) {
        checked(input(listOf("keydown", key)))
        try {
          Thread.sleep(LONG_PRESS_MS.toLong())
        } finally {
          checked(input(listOf("keyup", key)))
        }
      }
      return buildJsonObject {
        put("keys", JsonArray(keys.map(::JsonPrimitive)))
        put("longPress", true)
      }
    }
    val output = text(input(listOf("key") + keys.map(::keySpec)))
    return buildJsonObject {
      put("keys", JsonArray(keys.map(::JsonPrimitive)))
      put("input", output)
    }
  }

  private fun typeText(request: JsonObject): JsonObject {
    val value = request.string("text") ?: throw IllegalArgumentException("text: `text` is required")
    val replace = request.boolean("replace") == true
    if (replace) checked(input(listOf("key", "CTRL+A", "DEL")))
    checked(input(listOf("text", value)))
    return buildJsonObject {
      put("text", value)
      if (replace) put("cleared", "keys")
    }
  }

  private fun rotate(request: JsonObject): JsonObject {
    // The control channel's `value`: 0/90/180/270, portrait or landscape; apksim takes degrees.
    val args = listOfNotNull(request.string("value")?.let(::rotationSpec))
    val run =
      send((listOf("rotate") + args).joinToString(" ")) {
        cli.run(listOf("rotate", "--instance", instance) + args, COMMAND_TIMEOUT_MS)
      }
    return buildJsonObject { put("rotate", text(run)) }
  }

  /** Another size, in dp, at the display's density: apksim's own is fixed for the session. */
  private fun resize(request: JsonObject): JsonObject {
    val density = profileInfo["densityDpi"]?.intOrNull
    checkNotNull(density) { "resize: apksim did not say the display's density" }
    val (width, height) =
      listOf("widthDp", "heightDp").map { key ->
        val dp = request.number(key)
        require(dp != null && dp > 0) { "resize: `$key` is required" }
        Math.round(dp * density / 160.0)
      }
    val resized = text(ctl("resize $width $height"))
    return JsonObject(display() + ("resize" to JsonPrimitive(resized)))
  }

  /** The display's size, density (pixels a dp) and night mode. */
  private fun display(): JsonObject {
    val display = displayOf(ctlJson("windows"))
    return buildJsonObject {
      display?.forEach { (key, value) -> put(key, value) }
      profileInfo["densityDpi"]?.intOrNull?.let { put("density", it / 160.0) }
      put("night", NIGHT.find(text(ctl("night")))?.groupValues?.get(1) == "yes")
    }
  }

  private fun uimode(request: JsonObject): JsonObject {
    request.string("night")?.let { night ->
      require(night in setOf("yes", "no", "auto")) { "uimode: `night` is yes, no or auto" }
      text(ctl("night $night"))
    }
    return display()
  }

  /** Where the device is: `lat` and `lng` (with `altitude`, `accuracy`), or just reading it. */
  private fun location(request: JsonObject): JsonObject {
    val lat = request.number("lat")
    val lng = request.number("lng")
    require((lat == null) == (lng == null)) { "location: `lat` and `lng` go together" }
    if (lat != null) {
      val altitude = request.number("altitude")
      val accuracy = request.number("accuracy")
      val rest =
        if (accuracy != null) listOf(altitude ?: 0.0, accuracy) else listOfNotNull(altitude)
      text(ctl((listOf("location", "set", lat, lng) + rest).joinToString(" ")))
    } else {
      require(request.keys.none { it == "altitude" || it == "accuracy" }) {
        "location: `lat` and `lng` are required"
      }
    }
    val position = ctlJson("location state")["position"] as? JsonObject
    return buildJsonObject {
      for ((ours, theirs) in LOCATION_FIELDS) position?.get(theirs)?.let { put(ours, it) }
    }
  }

  private fun logcat(request: JsonObject): JsonObject {
    val op = request.string("op") ?: "dump"
    require(op == "dump" || op == "clear") { "logcat: `op` is dump or clear, not $op" }
    val run =
      checked(
        send("logcat -t ${ApksimLog.CAPACITY}") {
          cli.run(
            listOf("logcat", "--instance", instance, "-t", "${ApksimLog.CAPACITY}"),
            COMMAND_TIMEOUT_MS,
          )
        },
      )
    log.update(run.stdoutText().lines().filter(String::isNotBlank))
    return if (op == "clear") log.clear() else log.dump(request)
  }

  private fun am(args: List<String>): JsonObject {
    val run =
      checked(
        send(ApksimControl.amLine(args)) {
          cli.run(listOf("am", "--instance", instance) + args, COMMAND_TIMEOUT_MS)
        },
      )
    return buildJsonObject { put("am", run.stdoutText().trim()) }
  }

  /** The point a tap aims at: `x`,`y`, or the center of the `index`th node a selector matches. */
  private fun point(request: JsonObject): Triple<Int, Int, Node?> {
    val x = request.number("x")
    val y = request.number("y")
    if (x != null && y != null) return Triple(x.toInt(), y.toInt(), null)
    val selector = selectorOf(request)
    require(selector.isNotEmpty()) {
      "`x`,`y` or a selector (text, desc, resourceId, ...) is required"
    }
    val matches = nodes().filter { it.matches(selector) }
    val index = request.int("index") ?: 0
    val node =
      matches.getOrNull(index)
        ?: throw IllegalArgumentException(
          "no node matches $selector" + if (matches.isNotEmpty()) " at index $index" else "",
        )
    return Triple(node.centerX, node.centerY, node)
  }

  private fun nodes(): List<Node> {
    val dump = ctlJson("dump-views")
    val nodes = mutableListOf<Node>()
    (dump["windows"] as? JsonArray)?.forEach { window ->
      val title = (window as? JsonObject)?.string("title")
      (window as? JsonObject)?.get("root")?.let { collect(it, title, nodes) }
    }
    return nodes
  }

  private fun collect(element: JsonElement, window: String?, into: MutableList<Node>) {
    val view = element as? JsonObject ?: return
    if (view.boolean("shown") != false) Node.of(view, window)?.let(into::add)
    (view["children"] as? JsonArray)?.forEach { collect(it, window, into) }
  }

  private fun ctlJson(command: String): JsonObject {
    val run = checked(ctl(command))
    return json.parseToJsonElement(run.stdoutText()).jsonObject
  }

  private fun packageName(): String =
    component?.substringBefore('/')
      ?: throw IllegalStateException("the app's package is not known yet")

  private fun onAppLine(line: String) {
    err.println(line)
    // "droidsim: <package>: profile phone: 1080x2400 @420dpi (411x914 dp), en-US, light, ..."
    PROFILE_LINE.find(line)?.let { match ->
      val (profile, dpi, widthDp, heightDp) = match.destructured
      profileInfo["profile"] = JsonPrimitive(profile)
      profileInfo["densityDpi"] = JsonPrimitive(dpi.toInt())
      profileInfo["widthDp"] = JsonPrimitive(widthDp.toInt())
      profileInfo["heightDp"] = JsonPrimitive(heightDp.toInt())
    }
    val run = line.substringAfter("DROIDSIM-RUN ", missingDelimiterValue = "")
    if (run.isEmpty()) return
    val fields =
      run
        .split(' ')
        .mapNotNull { part ->
          part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
        }
        .toMap()
    when (run.substringBefore(' ')) {
      "entry" -> component = fields["component"]
      "bound" -> {
        fields["bind_ms"]?.toLongOrNull()?.let { startup["bindMs"] = JsonPrimitive(it) }
        fields["total_ms"]?.toLongOrNull()?.let { startup["totalMs"] = JsonPrimitive(it) }
      }
      "renderer" -> fields["renderer"]?.let { startup["renderer"] = JsonPrimitive(it) }
      "idle" -> {
        fields["idle_ms"]?.toLongOrNull()?.let { startup["idleMs"] = JsonPrimitive(it) }
        fields["component"]?.let { component = it }
        idle.complete(readyInfo())
      }
    }
  }

  private fun readyInfo(): JsonObject {
    val display = runCatching { displayOf(ctlJson("windows")) }.getOrNull()
    return buildJsonObject {
      component?.let {
        put("package", it.substringBefore('/'))
        put("activity", it)
      }
      put("sdk", APKSIM_SDK)
      display?.let { d ->
        d["width"]?.let { put("width", it) }
        d["height"]?.let { put("height", it) }
        put("display", d)
      }
      put("startup", JsonObject(startup.toMap()))
    }
  }

  private fun displayOf(windows: JsonObject): JsonObject? {
    val raw = windows.string("display") ?: return null
    // "0 0 1080 2400": the display's bounds.
    val parts = raw.trim().split(Regex("\\s+")).mapNotNull(String::toIntOrNull)
    if (parts.size != 4) return null
    return buildJsonObject {
      put("width", parts[2] - parts[0])
      put("height", parts[3] - parts[1])
      profileInfo.forEach { (key, value) -> put(key, value) }
      windows["rotation"]?.let { put("rotation", it) }
      windows["refreshRate"]?.let { put("refreshRate", it) }
    }
  }

  private fun stop(process: Process) {
    if (!process.isAlive) return
    runCatching { ctl("quit") }
    if (!process.waitFor(QUIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
      // Its engine is a grandchild: end the whole tree, not only the `android` launcher.
      process.descendants().forEach { it.destroyForcibly() }
      process.destroyForcibly()
    }
  }

  private fun emit(message: JsonObject) {
    synchronized(out) {
      out.println(message.toString())
      out.flush()
    }
  }

  private fun checked(run: ApksimCli.Run): ApksimCli.Run {
    if (run.exit != 0) {
      val detail = (run.stderr.ifBlank { run.stdoutText() }).trim()
      throw IllegalStateException(
        if (run.exit == 3) "the app is not running ($detail)"
        else "apksim exit ${run.exit}: $detail",
      )
    }
    return run
  }

  private fun text(run: ApksimCli.Run): String = checked(run).stdoutText().trim()

  private fun ctl(command: String): ApksimCli.Run =
    send(command) { cli.ctl(instance, listOf(command)) }

  private fun input(args: List<String>): ApksimCli.Run {
    val line = ApksimControl.inputLine(args) ?: return cli.input(instance, args)
    return send(line) { cli.input(instance, args) }
  }

  /** `socket` while commands go over apksim's control socket, `cli` once they cannot. */
  private fun transport(): String =
    if (control != null && !socketFailed && control.available()) "socket" else "cli"

  /**
   * [line] over apksim's control socket, as a [ApksimCli.Run] (`ERR` is exit 1, the app gone exit
   * 3); [fallback], an `android apksim` call, when the socket is not there or the command could not
   * be sent. A command apksim took but did not answer is not sent again: it may have acted.
   */
  private fun send(line: String, fallback: () -> ApksimCli.Run): ApksimCli.Run {
    val control = control
    if (control == null || socketFailed || !control.available()) return fallback()
    return try {
      val reply = control.send(line, COMMAND_TIMEOUT_MS)
      if (reply.ok) ApksimCli.Run(0, reply.payload, "")
      else ApksimCli.Run(1, ByteArray(0), reply.error)
    } catch (e: ApksimControl.NotSent) {
      if (app?.isAlive != false) {
        socketFailed = true
        err.println("apksim-bridge: ${e.message}; using `android apksim` from now on")
      }
      fallback()
    } catch (e: ApksimControl.TimedOut) {
      ApksimCli.Run(124, ByteArray(0), e.message ?: "timed out")
    } catch (e: java.io.IOException) {
      // The socket closing is usually the app ending: give its process a moment to say so.
      val gone = app?.waitFor(EXIT_GRACE_MS, TimeUnit.MILLISECONDS) == true
      ApksimCli.Run(if (gone) 3 else 1, ByteArray(0), "control socket: ${e.message}")
    }
  }

  /** A node of apksim's view dump (views and Compose's accessibility nodes alike). */
  internal data class Node(
    val cls: String?,
    val text: String?,
    val desc: String?,
    val resourceId: String?,
    val bounds: List<Int>,
    val clickable: Boolean,
    val window: String?,
    val focused: Boolean = false,
  ) {
    val centerX: Int
      get() = (bounds[0] + bounds[2]) / 2

    val centerY: Int
      get() = (bounds[1] + bounds[3]) / 2

    fun matches(selector: Map<String, JsonPrimitive>): Boolean =
      selector.isNotEmpty() &&
        selector.all { (key, value) ->
          when (key) {
            "text" -> text == value.contentOrNull
            "textContains" -> text?.contains(value.content, ignoreCase = true) == true
            "desc" -> desc == value.contentOrNull
            "descContains" -> desc?.contains(value.content, ignoreCase = true) == true
            "resourceId" ->
              resourceId == value.contentOrNull || resourceId?.endsWith("/${value.content}") == true
            "cls" -> cls == value.contentOrNull || cls?.endsWith(".${value.content}") == true
            "clickable" -> clickable == value.booleanOrNull
            else -> false
          }
        }

    fun toJson(): JsonObject = buildJsonObject {
      cls?.let { put("cls", it) }
      text?.let { put("text", it) }
      desc?.let { put("desc", it) }
      resourceId?.let { put("resourceId", it) }
      put("bounds", buildJsonArray { bounds.forEach { add(JsonPrimitive(it)) } })
      if (clickable) put("flags", buildJsonArray { add(JsonPrimitive("clickable")) })
    }

    companion object {
      fun of(view: JsonObject, window: String?): Node? {
        val bounds =
          (view["bounds"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
            ?.takeIf { it.size == 4 } ?: return null
        return Node(
          cls = view.string("class"),
          text = view.string("text"),
          desc = view.string("contentDescription") ?: view.string("desc"),
          resourceId = view.string("resourceId"),
          bounds = bounds,
          clickable = view.boolean("clickable") == true,
          window = window,
        )
      }
    }
  }

  companion object {
    /**
     * `am`'s arguments for one extra, typed as the simulator's own control channel types it
     * (`Intents.putExtras`): a string, boolean, int, long or double, an array of strings, or
     * `{"type": ..., "value": ...}`. Anything else is refused rather than sent as another type.
     */
    internal fun extraArgs(key: String, value: JsonElement): List<String> {
      fun list(values: JsonArray) =
        values.joinToString(",") { (it as JsonPrimitive).content.replace(",", "\\,") }
      return when {
        value is JsonObject && "type" in value -> {
          val type = (value["type"] as? JsonPrimitive)?.contentOrNull
          val v = value["value"]
          fun text() =
            (v as? JsonPrimitive)?.content
              ?: throw IllegalArgumentException("extra $key: $type needs a value")
          when (type) {
            "string" -> listOf("--es", key, text())
            "int" -> listOf("--ei", key, text())
            "long" -> listOf("--el", key, text())
            "float" -> listOf("--ef", key, text())
            "double" -> listOf("--ed", key, text())
            "boolean" -> listOf("--ez", key, text())
            "uri" -> listOf("--eu", key, text())
            "component" -> listOf("--ecn", key, text())
            "null" -> listOf("--esn", key)
            "string[]" -> listOf("--esa", key, list(v as? JsonArray ?: JsonArray(emptyList())))
            "int[]" -> listOf("--eia", key, list(v as? JsonArray ?: JsonArray(emptyList())))
            else -> throw IllegalArgumentException("unknown extra type $type for $key")
          }
        }
        value is JsonArray && value.all { it is JsonPrimitive && it.isString } ->
          listOf("--esa", key, list(value))
        value is JsonPrimitive && value.isString -> listOf("--es", key, value.content)
        value is JsonPrimitive && value.booleanOrNull != null -> listOf("--ez", key, value.content)
        value is JsonPrimitive && value.intOrNull != null -> listOf("--ei", key, value.content)
        value is JsonPrimitive && value.longOrNull != null -> listOf("--el", key, value.content)
        value is JsonPrimitive && value.doubleOrNull != null -> listOf("--ed", key, value.content)
        else -> throw IllegalArgumentException("unsupported extra $key: $value")
      }
    }

    /** `am` intent arguments from a request's `component`, `action`, `data` and `extras`. */
    internal fun intentArgs(request: JsonObject, packageName: () -> String): List<String> =
      buildList {
        // The control channel nests the intent under `intent`; a flat request is taken too.
        val intent = request["intent"] as? JsonObject ?: request
        intent.string("component")?.let {
          // `.Main` or a class name alone is an activity of the app's own package.
          addAll(listOf("-n", if ('/' in it) it else "${packageName()}/$it"))
        }
        intent.string("action")?.let { addAll(listOf("-a", it)) }
        intent.string("data")?.let { addAll(listOf("-d", it)) }
        intent.string("type")?.let { addAll(listOf("-t", it)) }
        intent.string("package")?.let { addAll(listOf("-p", it)) }
        intent["categories"]?.let { categories ->
          val names =
            (categories as? JsonArray)?.map {
              (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                ?: throw IllegalArgumentException("intent categories are strings: $categories")
            } ?: throw IllegalArgumentException("intent categories are an array: $categories")
          names.forEach { addAll(listOf("-c", it)) }
        }
        intent["flags"]?.let { addAll(listOf("-f", "${intentFlags(it)}")) }
        require(isNotEmpty()) {
          "an intent needs a component, action, data, type, package or category"
        }
        (intent["extras"] as? JsonObject)?.forEach { (key, value) -> addAll(extraArgs(key, value)) }
        val known =
          setOf(
            "component",
            "action",
            "data",
            "type",
            "package",
            "categories",
            "flags",
            "extras",
          )
        if (request["intent"] is JsonObject) {
          val unknown = intent.keys - known
          require(unknown.isEmpty()) { "this backend cannot carry intent fields $unknown" }
        }
      }

    /**
     * An intent's `flags` as the control channel takes them (`Intents.flags`): an int, a name or an
     * array of both. A name is `FLAG_…`, or short for `FLAG_ACTIVITY_…` or else `FLAG_…`, as
     * `NEW_TASK` or `RECEIVER_FOREGROUND`. The CLI has no `android.content.Intent` to read them
     * from, hence [INTENT_FLAGS].
     */
    internal fun intentFlags(value: JsonElement): Int {
      val items = value as? JsonArray ?: JsonArray(listOf(value))
      return items.fold(0) { flags, item ->
        val primitive =
          item as? JsonPrimitive ?: throw IllegalArgumentException("bad intent flag: $item")
        val number = if (primitive.isString) null else primitive.intOrNull
        flags or
          (number
            ?: primitive.content.let { name ->
              val full = if (name.startsWith("FLAG_")) name else "FLAG_ACTIVITY_$name"
              INTENT_FLAGS[full]
                ?: INTENT_FLAGS["FLAG_$name"]
                ?: throw IllegalArgumentException("unknown intent flag: $name")
            })
      }
    }

    /** `android.content.Intent`'s public `FLAG_*` constants. */
    private val INTENT_FLAGS =
      mapOf(
        "FLAG_GRANT_READ_URI_PERMISSION" to 0x1,
        "FLAG_GRANT_WRITE_URI_PERMISSION" to 0x2,
        "FLAG_FROM_BACKGROUND" to 0x4,
        "FLAG_DEBUG_LOG_RESOLUTION" to 0x8,
        "FLAG_EXCLUDE_STOPPED_PACKAGES" to 0x10,
        "FLAG_INCLUDE_STOPPED_PACKAGES" to 0x20,
        "FLAG_GRANT_PERSISTABLE_URI_PERMISSION" to 0x40,
        "FLAG_GRANT_PREFIX_URI_PERMISSION" to 0x80,
        "FLAG_DIRECT_BOOT_AUTO" to 0x100,
        "FLAG_ACTIVITY_REQUIRE_DEFAULT" to 0x200,
        "FLAG_ACTIVITY_REQUIRE_NON_BROWSER" to 0x400,
        "FLAG_ACTIVITY_MATCH_EXTERNAL" to 0x800,
        "FLAG_ACTIVITY_LAUNCH_ADJACENT" to 0x1000,
        "FLAG_ACTIVITY_RETAIN_IN_RECENTS" to 0x2000,
        "FLAG_ACTIVITY_TASK_ON_HOME" to 0x4000,
        "FLAG_ACTIVITY_CLEAR_TASK" to 0x8000,
        "FLAG_ACTIVITY_NO_ANIMATION" to 0x10000,
        "FLAG_ACTIVITY_REORDER_TO_FRONT" to 0x20000,
        "FLAG_ACTIVITY_NO_USER_ACTION" to 0x40000,
        "FLAG_ACTIVITY_CLEAR_WHEN_TASK_RESET" to 0x80000,
        "FLAG_ACTIVITY_NEW_DOCUMENT" to 0x80000,
        "FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY" to 0x100000,
        "FLAG_ACTIVITY_RESET_TASK_IF_NEEDED" to 0x200000,
        "FLAG_ACTIVITY_BROUGHT_TO_FRONT" to 0x400000,
        "FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS" to 0x800000,
        "FLAG_ACTIVITY_PREVIOUS_IS_TOP" to 0x1000000,
        "FLAG_ACTIVITY_FORWARD_RESULT" to 0x2000000,
        "FLAG_ACTIVITY_CLEAR_TOP" to 0x4000000,
        "FLAG_ACTIVITY_MULTIPLE_TASK" to 0x8000000,
        "FLAG_ACTIVITY_NEW_TASK" to 0x10000000,
        "FLAG_ACTIVITY_SINGLE_TOP" to 0x20000000,
        "FLAG_ACTIVITY_NO_HISTORY" to 0x40000000,
        "FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS" to 0x200000,
        "FLAG_RECEIVER_NO_ABORT" to 0x8000000,
        "FLAG_RECEIVER_FOREGROUND" to 0x10000000,
        "FLAG_RECEIVER_REPLACE_PENDING" to 0x20000000,
        "FLAG_RECEIVER_REGISTERED_ONLY" to 0x40000000,
      )

    /** The selector's fields (`SELECTOR_KEYS`, declared later, so not usable here). */
    private val SELECTOR_FIELDS =
      setOf("text", "textContains", "desc", "descContains", "resourceId", "cls", "clickable")
    internal val INTENT_FIELDS =
      setOf(
        "intent",
        "component",
        "action",
        "data",
        "type",
        "package",
        "categories",
        "flags",
        "extras",
      )
    private val POINT_FIELDS = setOf("x", "y", "index", "selector") + SELECTOR_FIELDS

    /**
     * The request fields each command takes on this backend: the control schema's
     * (`docs/schema/android-simulator-control.schema.json`) less what apksim cannot do. Any other
     * field is refused by name rather than ignored, so a request never silently does less here than
     * in the simulator (and `compare` never sends the backends different operations).
     */
    private val FIELDS: Map<String, Set<String>> =
      mapOf(
        "info" to setOf("display"),
        "ping" to emptySet(),
        // `format` and `quality` are a wish: the answer's `codec` says PNG.
        "screenshot" to setOf("path", "display", "format", "quality", "ifNoneMatch"),
        "hierarchy" to setOf("path", "flat"),
        "find" to setOf("selector") + SELECTOR_FIELDS,
        "tap" to POINT_FIELDS,
        "touch" to setOf("action", "x", "y", "pointers", "pointerIndex", "display", "t", "history"),
        "scroll" to setOf("x", "y", "vscroll", "hscroll", "settleMs", "display"),
        "longPress" to POINT_FIELDS + "durationMs",
        "swipe" to setOf("x1", "y1", "x2", "y2", "durationMs", "holdMs", "steps"),
        "key" to setOf("key", "longPress"),
        "back" to setOf("display"),
        "text" to setOf("text", "replace"),
        "rotate" to setOf("value"),
        "resize" to setOf("widthDp", "heightDp"),
        "display" to setOf("display"),
        "uimode" to setOf("night"),
        "location" to setOf("lat", "lng", "altitude", "accuracy"),
        // Not `forceStop`: apksim's `am start -S` is refused (one app process, one task).
        "startActivity" to INTENT_FIELDS + "display",
        "broadcast" to INTENT_FIELDS,
        "forceStop" to emptySet(),
        "logcat" to ApksimLog.FIELDS,
        "wait" to setOf("until", "ms", "settleMs", "quietMs", "display"),
        "snapshotData" to setOf("to"),
        "quit" to emptySet(),
        "restart" to setOf("keepData", "clearData", "settle"),
        "apksim" to setOf("args"),
      )
    private val ENVELOPE = setOf("cmd", "id", "device")

    /** Refuses [request]'s fields that [cmd] does not take here, and any display but the first. */
    internal fun checkFields(cmd: String, request: JsonObject) {
      val allowed = FIELDS[cmd] ?: return // An unknown command is answered by name later.
      val unsupported = request.keys - ENVELOPE - allowed
      require(unsupported.isEmpty()) {
        "$cmd: the apksim backend does not take ${unsupported.sorted().joinToString()}"
      }
      request["display"]?.let { display ->
        require((display as? JsonPrimitive)?.contentOrNull == "0") {
          "$cmd: the apksim backend has one display, 0 (not $display)"
        }
      }
    }

    private const val DRAG_STEPS = 5
    private const val STILL_QUIET_MS = 400L // Stillness.DEFAULT_QUIET_MS
    private const val STILL_TIMEOUT_MS = 3_000L // Stillness.DEFAULT_TIMEOUT_MS
    private const val STILL_POLL_MS = 100L
    private const val KEPT_MARKER = "apksim-instance"

    /**
     * Whether a start with the supervisor's restore directory [dir] reuses [instance]'s data: only
     * when this bridge's own `snapshotData` marked it so. Any other restore is not one apksim can
     * do.
     */
    fun keepsInstanceData(dir: File?, instance: String): Boolean =
      dir != null && File(dir, KEPT_MARKER).let { it.isFile && it.readText() == instance }

    /** The API level apksim's framework is (android-17.0.0_r1). */
    const val APKSIM_SDK = 37
    const val EXIT_NOT_STARTED = 2
    private const val VERSION_TIMEOUT_MS = 10 * 60_000L // The first call downloads the pack.
    private const val READY_TIMEOUT_MS = 2 * 60_000L
    private const val COMMAND_TIMEOUT_MS = 30_000L
    private const val QUIT_WAIT_MS = 3_000L
    private const val EXIT_GRACE_MS = 500L
    private const val LONG_PRESS_MS = 600
    private const val SWIPE_MS = 300

    private val PROFILE_LINE = Regex("""profile (\S+): \d+x\d+ @(\d+)dpi \((\d+)x(\d+) dp\)""")

    /** The commands this backend answers: what [checkFields] knows the fields of. */
    val SUPPORTED: List<String> = FIELDS.keys.toList()

    private val TOUCH_ACTIONS = setOf("down", "move", "up", "cancel")
    private val FRAME_COUNTERS = Regex("""\b(?:latches|transactions)=\d+""")
    /** `Night mode: no (configuration night=no)`: what is shown, not the setting (`auto`). */
    private val NIGHT = Regex("""configuration night=(\w+)""")
    private val LOCATION_FIELDS =
      mapOf(
        "lat" to "latitude",
        "lng" to "longitude",
        "altitude" to "altitude",
        "accuracy" to "accuracy",
      )

    private fun sha256(bytes: ByteArray): String =
      java.util.HexFormat.of()
        .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))

    internal val SELECTOR_KEYS =
      setOf("text", "textContains", "desc", "descContains", "resourceId", "cls", "clickable")

    /**
     * A request's selector: its nested `selector`, or its own selector fields. A nested selector's
     * condition that apksim cannot test is refused, not dropped, so a tap never acts on a node that
     * matches less than was asked (a flat request's fields are checked by [checkFields]).
     */
    internal fun selectorOf(
      request: JsonObject,
      backend: String = "apksim",
    ): Map<String, JsonPrimitive> {
      val nested = request["selector"] as? JsonObject
      if (nested != null) {
        val unknown = nested.keys - SELECTOR_KEYS
        require(unknown.isEmpty()) {
          "the $backend backend cannot select by ${unknown.sorted().joinToString(", ")} " +
            "(it selects by ${SELECTOR_KEYS.joinToString(", ")})"
        }
      }
      val source = nested ?: request
      return source
        .filterKeys { it in SELECTOR_KEYS }
        .mapValues { (k, v) ->
          v as? JsonPrimitive ?: throw IllegalArgumentException("selector `$k` is not a value: $v")
        }
    }

    /** A rotation as apksim takes it: degrees, with `portrait` 0 and `landscape` 90. */
    internal fun rotationSpec(value: String): String =
      when (value.lowercase()) {
        "portrait" -> "0"
        "landscape" -> "90"
        else -> value
      }

    /** A key name as apksim takes it: `KEYCODE_BACK` and `BACK` alike. */
    internal fun keySpec(key: String): String = key.removePrefix("KEYCODE_")

    internal fun exitReason(code: Int?): String =
      when (code) {
        null -> "still running"
        0 -> "the app finished"
        1 -> "the app crashed"
        2 -> "the app could not start (install failure, unsupported ABI, minSdk, no activity)"
        3 -> "ANR: the main thread stopped responding"
        124 -> "timeout"
        else -> "exit $code"
      }

    /** A PNG's width and height, from its IHDR chunk. */
    internal fun pngSize(bytes: ByteArray): Pair<Int, Int> {
      require(bytes.size >= 24 && bytes[1] == 'P'.code.toByte()) { "not a PNG" }
      fun int(at: Int) =
        ((bytes[at].toInt() and 0xff) shl 24) or
          ((bytes[at + 1].toInt() and 0xff) shl 16) or
          ((bytes[at + 2].toInt() and 0xff) shl 8) or
          (bytes[at + 3].toInt() and 0xff)
      return int(16) to int(20)
    }

    /** `apksim-bridge <apk> [--profile NAME] [--instance NAME] [--fresh] [--headless|--window]`. */
    fun main(args: List<String>) {
      if (args.isEmpty() || "--help" in args || "-h" in args) {
        println(USAGE)
        return
      }
      val apk = File(args.first())
      if (!apk.isFile) {
        System.err.println("apksim-bridge: no such APK: $apk")
        exitProcess(EXIT_NOT_STARTED)
      }
      val rest = args.drop(1)
      val instance =
        rest.flagValue("--instance")
          ?: "sim-${apk.nameWithoutExtension}-${ProcessHandle.current().pid()}"
      val flags = buildList {
        val display = runCatching {
          ApksimProfiles.of(rest.flagValue("--profile"), rest.flagValue("--qualifiers"))
        }
        display.exceptionOrNull()?.let {
          System.err.println("apksim-bridge: ${it.message}")
          exitProcess(EXIT_NOT_STARTED)
        }
        display.getOrThrow()?.let { addAll(listOf("--profile", it)) }
        if ("--fresh" in rest) add("--fresh")
        // apksim fails (exit 2) with no display unless headless; with none, run without a window.
        val window = "--window" in rest && hasDisplay()
        add(if (window) "--window" else "--headless")
        // `--data-layer-hub`: an `--experimental` device on the launch's Data Layer (ApksimPeer).
        val peer = runCatching { ApksimPeer.runFlags(rest) }
        peer.exceptionOrNull()?.let {
          System.err.println("apksim-bridge: ${it.message}")
          exitProcess(EXIT_NOT_STARTED)
        }
        addAll(peer.getOrThrow())
      }
      // The control socket is undocumented: `--transport cli` (or the environment) sends every
      // command through `android apksim` instead, should an Android CLI update change it.
      val transport =
        rest.flagValue("--transport") ?: System.getenv(TRANSPORT_ENV)?.takeIf { it.isNotBlank() }
      if (transport != null && transport !in setOf("socket", "cli")) {
        System.err.println("apksim-bridge: --transport is socket or cli, not $transport")
        exitProcess(EXIT_NOT_STARTED)
      }
      val socket = if (transport == "cli") null else ApksimControl.socketOf(instance)
      val code =
        ApksimBridge(
            apk,
            instance,
            flags,
            cli = ApksimCli.fromEnvironment(JailProxy.properties(JailProxy.start())),
            controlSocket = socket,
            keepAlive = "--keep-alive" in rest,
            relaunch = "--relaunch" in rest,
          )
          .run(System.`in`.bufferedReader())
      exitProcess(code)
    }

    private fun hasDisplay(): Boolean {
      val os = System.getProperty("os.name").lowercase()
      return !os.contains("linux") ||
        !System.getenv("DISPLAY").isNullOrBlank() ||
        !System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
    }

    private fun List<String>.flagValue(flag: String): String? =
      indexOf(flag).takeIf { it >= 0 }?.let { getOrNull(it + 1) }

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
      (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.number(key: String): Double? =
      (this[key] as? JsonPrimitive)?.doubleOrNull

    const val TRANSPORT_ENV = "ANDROID_SIMULATOR_APKSIM_TRANSPORT"

    private const val USAGE =
      """usage: android-simulator apksim-bridge <app.apk> [--profile NAME] [--qualifiers Q] [--instance NAME]
                                       [--fresh] [--headless | --window] [--transport socket|cli]
                                       [--keep-alive | --relaunch]
                                       [--data-layer-hub PORT|PATH --data-layer-node ID]

Run the APK in the Android CLI's experimental `android apksim` (the real AOSP framework on a host
ART; macOS arm64 and Linux x86_64) and speak the simulator's JSON-lines control protocol on stdio:
a `ready` event, then one reply per request. The commands mapped: info, ping, screenshot,
hierarchy, find, tap, touch, scroll, longPress, swipe, key, back, text, rotate, resize, display,
uimode, location, startActivity, broadcast, forceStop, logcat (dump), wait, restart (keepData,
settle), quit; {"cmd":"apksim","args":[...]} runs any `android apksim` subcommand. `ready` has the
backend's `capabilities`: the commands this Android CLI's engine really answers.
The app's log goes to stderr. simulator_launch with `backend: "apksim"` starts this.

--profile NAME   apksim's device profile: phone (default), phone-small, foldable, tablet, tv, wear,
                 auto, or a profile's JSON file
--qualifiers Q   the profile's display as Android qualifiers (w192dp-h192dp-round-watch-xhdpi)
--instance NAME  apksim's data sandbox (~/.apksim/run/NAME); default: one per bridge
--fresh          wipe the app's data first
--data-layer-hub PORT|PATH  experimental: join the Wearable Data Layer hub there, as
                 --data-layer-node ID (named --data-layer-name NAME), through lib-apksim/'s peer;
                 relies on undocumented apksim internals
--window         show apksim's window (default headless)
--keep-alive     when the app ends (its last activity finished, a crash), report it and keep the
                 bridge running for `restart` (`quit` ends it); by default the bridge ends with it
--relaunch       when the app finishes, start it again with its data, as there is no home screen
--transport T    socket (default): commands go over the engine's control socket, falling back to
                 `android apksim` when it is missing; cli: always `android apksim` (about 0.6 s a
                 command). Also ANDROID_SIMULATOR_APKSIM_TRANSPORT.

`android` is found on PATH, or set ANDROID_SIMULATOR_APKSIM_ANDROID to its path."""
  }
}

/** Runs `android --no-metrics apksim -- ...`, with the environment flag apksim requires. */
internal class ApksimCli(
  private val android: String,
  /** System properties for the app (`-Dname=value`): where the network is ([JailProxy]). */
  private val properties: List<String> = emptyList(),
) {
  class Run(val exit: Int, val stdout: ByteArray, val stderr: String) {
    fun stdoutText(): String = stdout.toString(Charsets.UTF_8)
  }

  private fun command(args: List<String>): ProcessBuilder =
    ProcessBuilder(listOf(android, "--no-metrics", "apksim", "--") + args).apply {
      environment()[ENABLE_ENV] = "1"
      if (properties.isNotEmpty()) {
        val given = listOfNotNull(environment()[VM_OPTIONS_ENV])
        environment()[VM_OPTIONS_ENV] = (given + properties).joinToString(" ")
      }
    }

  fun start(args: List<String>): Process = command(args).redirectErrorStream(true).start()

  fun run(args: List<String>, timeoutMs: Long): Run {
    val process = command(args).start()
    val stderr = StringBuilder()
    val drain =
      thread(isDaemon = true) {
        process.errorStream.bufferedReader().forEachLine { line ->
          // The JVM's notice of JAVA_TOOL_OPTIONS is not apksim's.
          if (!line.startsWith("Picked up ")) stderr.appendLine(line)
        }
      }
    // Read concurrently too, so a command that stalls with its stdout open still times out.
    val stdout = CompletableFuture.supplyAsync { process.inputStream.readBytes() }
    if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
      process.descendants().forEach { it.destroyForcibly() }
      process.destroyForcibly()
      val partial = runCatching { stdout.get(1, TimeUnit.SECONDS) }.getOrDefault(ByteArray(0))
      return Run(124, partial, "timed out after ${timeoutMs / 1000}s")
    }
    val bytes = stdout.get(5, TimeUnit.SECONDS)
    drain.join(1_000)
    return Run(process.exitValue(), bytes, stderr.toString())
  }

  fun ctl(instance: String, args: List<String>): Run = run(listOf("ctl", instance) + args, 30_000)

  fun input(instance: String, args: List<String>): Run =
    run(listOf("input", "--instance", instance) + args, 30_000)

  companion object {
    const val ENABLE_ENV = "ANDROID_CLI_APKSIM"
    /** Options for the engine's own VM, which is the app's. */
    const val VM_OPTIONS_ENV = "DROIDSIM_VM_OPTIONS"
    const val ANDROID_ENV = "ANDROID_SIMULATOR_APKSIM_ANDROID"

    fun fromEnvironment(
      properties: List<String> = emptyList(),
      env: Map<String, String> = System.getenv(),
    ): ApksimCli = ApksimCli(env[ANDROID_ENV]?.takeIf { it.isNotBlank() } ?: "android", properties)

    /**
     * An apksim instance name no other session on this host uses: [base], this JVM's pid and a
     * counter. apksim keeps an instance's data until it is removed ([removeInstance]).
     */
    fun uniqueInstance(base: String): String =
      "$base-${ProcessHandle.current().pid()}-${instances.incrementAndGet()}"

    private val instances = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Deletes [instance]'s data (`~/.apksim/run/<instance>`), which apksim has no command for, once
     * its engine is gone. Best effort: the directory is apksim's own, undocumented.
     */
    fun removeInstance(instance: String) {
      require(instance.isNotBlank() && '/' !in instance && !instance.startsWith('.'))
      val dir = File(System.getProperty("user.home"), ".apksim/run/$instance")
      if (dir.isDirectory) dir.deleteRecursively()
    }
  }
}
