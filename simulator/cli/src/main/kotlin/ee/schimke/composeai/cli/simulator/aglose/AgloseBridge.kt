package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApksimBridge
import java.awt.Rectangle
import java.io.BufferedReader
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.Base64
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `android-simulator aglose-bridge <apk>`: runs the APK in aglose's apksim, through that project's
 * JVM client, and speaks this simulator's JSON-lines control protocol on stdio, as [ApksimBridge]
 * does for the Android CLI's `android apksim`. The two apksims are unrelated.
 *
 * An experiment, to try the client as a real user of it: `compare --with aglose` runs on it, and
 * `--window` shows the app in the simulator's own desktop window.
 */
internal class AgloseBridge(
  private val launch: (fresh: Boolean) -> AgloseApp,
  private val out: PrintStream = System.out,
  private val err: PrintStream = System.err,
  /** What the app ending by itself does: the bridge exits with it. */
  private val onAppExit: (Int) -> Unit = { exitProcess(it) },
  /** Called with each app started, the one a `restart` starts too: the live frames' source. */
  private val onStarted: (AgloseApp) -> Unit = {},
) {
  private lateinit var app: AgloseApp

  /** Starts the app and says `ready`. */
  fun start(fresh: Boolean) {
    app = started(fresh)
    emit(
      JsonObject(
        info() +
          buildJsonObject {
            put("event", "ready")
            put("backend", "aglose")
          },
      ),
    )
  }

  /** Answers requests until `quit` or [input] ends, then ends the app. */
  fun run(input: BufferedReader): Int {
    for (line in input.lineSequence()) {
      if (line.isBlank()) continue
      val request = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
      if (request == null) {
        err.println("aglose-bridge: not a JSON object: $line")
        continue
      }
      emit(reply(request))
      if (request.string("cmd") == "quit") break
    }
    close()
    return 0
  }

  fun close() {
    val old = app
    retired = old
    old.close()
  }

  /** The app whose exit is this bridge's doing, not its own. */
  @Volatile private var retired: AgloseApp? = null

  private fun started(fresh: Boolean): AgloseApp {
    val started = launch(fresh)
    started.exit.thenAccept { exit ->
      if (retired === started) return@thenAccept
      emit(
        buildJsonObject {
          put("event", "exit")
          put("code", exit.status)
          put("reason", exit.reason)
        },
      )
      onAppExit(exit.status)
    }
    onStarted(started)
    return started
  }

  internal fun reply(request: JsonObject): JsonObject {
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
    return JsonObject(request.filterKeys { it == "id" } + result)
  }

  private fun handle(request: JsonObject): JsonObject {
    val cmd = request.string("cmd") ?: throw IllegalArgumentException("`cmd` is required")
    val allowed =
      FIELDS[cmd]
        ?: throw IllegalArgumentException(
          "unknown command: $cmd (the aglose backend supports ${FIELDS.keys.joinToString()})",
        )
    val unsupported = request.keys - setOf("cmd", "id", "device") - allowed
    require(unsupported.isEmpty()) {
      "$cmd: the aglose backend does not take ${unsupported.sorted().joinToString()}"
    }
    return when (cmd) {
      "ping" -> buildJsonObject { put("pong", app.command("ping") == "pong") }
      "info" -> info()
      "screenshot" -> screenshot(request)
      "hierarchy" -> buildJsonObject { put("nodes", JsonArray(nodes())) }
      "find" ->
        nodes()
          .filter { matches(it, ApksimBridge.selectorOf(request)) }
          .let {
            buildJsonObject {
              put("count", it.size)
              put("nodes", JsonArray(it))
            }
          }
      "tap" -> tap(request)
      "touch" ->
        act("touch ${request.string("action")} ${request.whole("x")} ${request.whole("y")}")
      "scroll" ->
        // The control channel's positive vscroll is a wheel turned up, as apksim's amount is.
        act("wheel ${request.whole("x")} ${request.whole("y")} ${request.number("vscroll") ?: 0.0}")
      "longPress" -> longPress(request)
      "swipe" -> {
        val points = listOf("x1", "y1", "x2", "y2").map { request.whole(it) }
        act("swipe ${points.joinToString(" ")} ${request.int("durationMs") ?: SWIPE_MS}")
      }
      "key" -> {
        val key = request.string("key") ?: throw IllegalArgumentException("key: `key` is required")
        val meta =
          (request["meta"] as? JsonArray)?.joinToString("") { " " + it.jsonPrimitive.content }
        act("key ${ApksimBridge.keySpec(key)}" + if (meta.isNullOrEmpty()) "" else " 1$meta")
      }
      "back" -> act("back")
      "text" -> text(request)
      "rotate" -> act("rotate ${request.string("value") ?: "right"}")
      "resize" -> resize(request)
      "wait" -> settle(request)
      "restart" -> restart(request)
      "quit" -> buildJsonObject { put("quit", "ok") }
      else -> error("unreachable: $cmd")
    }
  }

  private fun info(): JsonObject {
    val tree = Json.parseToJsonElement(app.command("ui tree")).jsonObject
    val display = tree.getValue("display").jsonObject
    val width = display.getValue("width").jsonPrimitive.int()
    val height = display.getValue("height").jsonPrimitive.int()
    val density = display.getValue("density").jsonPrimitive.doubleOrNull ?: 1.0
    return buildJsonObject {
      put("backend", "aglose")
      tree.string("activity")?.let { put("activity", it) }
      put("width", width)
      put("height", height)
      put(
        "display",
        buildJsonObject {
          put("width", width)
          put("height", height)
          put("densityDpi", (density * DP_DPI).toInt())
          put("widthDp", (width / density).toInt())
          put("heightDp", (height / density).toInt())
        },
      )
    }
  }

  private fun screenshot(request: JsonObject): JsonObject {
    val png = app.screenshot()
    val (width, height) = ApksimBridge.pngSize(png)
    return buildJsonObject {
      put("width", width)
      put("height", height)
      val path = request.string("path")
      if (path == null) put("png", Base64.getEncoder().encodeToString(png))
      else {
        File(path).writeBytes(png)
        put("path", File(path).absolutePath)
      }
    }
  }

  /**
   * Every accessibility node on the display, in the control channel's shape. `ui find` needs a
   * condition and stops at 20 nodes unless told otherwise; all of ours have `enabled`, either way.
   * Its `offscreen` also marks a row behind an app's bottom bar, which the simulator's hierarchy
   * keeps, so what is off the display is told by the bounds, the first node being a whole window.
   */
  private fun nodes(): List<JsonObject> {
    val found =
      listOf(true, false).flatMap { enabled ->
        val answer = app.command("ui find enabled=$enabled limit=$MAX_NODES")
        if (!answer.startsWith("{")) throw IllegalStateException("apksim: $answer")
        Json.parseToJsonElement(answer).jsonObject.getValue("nodes").jsonArray.map { it.jsonObject }
      }
    val screen = found.firstOrNull()?.let(::bounds) ?: return emptyList()
    return found
      .filter { it.boolean("offscreen") != true || bounds(it).intersects(screen) }
      .map(::node)
  }

  private fun bounds(node: JsonObject): Rectangle {
    val (left, top, right, bottom) =
      node.getValue("bounds").jsonArray.map { it.jsonPrimitive.int() }
    return Rectangle(left, top, right - left, bottom - top)
  }

  private fun node(from: JsonObject): JsonObject = buildJsonObject {
    from["role"]?.let { put("cls", it) }
    from["text"]?.let { put("text", it) }
    from["desc"]?.let { put("desc", it) }
    (from["resId"] ?: from["testTag"])?.let { put("resourceId", it) }
    put("bounds", from.getValue("bounds"))
    if (from.boolean("clickable") == true) put("flags", JsonArray(listOf(CLICKABLE)))
  }

  private fun matches(node: JsonObject, selector: Map<String, JsonPrimitive>): Boolean =
    selector.isNotEmpty() &&
      selector.all { (key, value) ->
        when (key) {
          "text" -> node.string("text") == value.content
          "textContains" -> node.string("text")?.contains(value.content, ignoreCase = true) == true
          "desc" -> node.string("desc") == value.content
          "descContains" -> node.string("desc")?.contains(value.content, ignoreCase = true) == true
          "resourceId" ->
            node.string("resourceId").let {
              it == value.content || it?.endsWith("/${value.content}") == true
            }
          "cls" -> node.string("cls") == value.content.substringAfterLast('.')
          "clickable" -> ("flags" in node) == value.booleanOrNull
          else -> false
        }
      }

  /** `x`,`y`, or the center of the `index`th node the selector matches. */
  private fun point(request: JsonObject): Pair<Int, Int> {
    if (request["x"] != null && request["y"] != null)
      return request.whole("x") to request.whole("y")
    val selector = ApksimBridge.selectorOf(request)
    require(selector.isNotEmpty()) { "`x`,`y` or a selector (text, desc, ...) is required" }
    val node =
      nodes().filter { matches(it, selector) }.getOrNull(request.int("index") ?: 0)
        ?: throw IllegalArgumentException("no node matches $selector")
    val (left, top, right, bottom) =
      node.getValue("bounds").jsonArray.map { it.jsonPrimitive.int() }
    return (left + right) / 2 to (top + bottom) / 2
  }

  private fun tap(request: JsonObject): JsonObject {
    val (x, y) = point(request)
    act("tap $x $y")
    return buildJsonObject {
      put("x", x)
      put("y", y)
    }
  }

  private fun longPress(request: JsonObject): JsonObject {
    val (x, y) = point(request)
    val holdMs = request.int("durationMs") ?: LONG_PRESS_MS
    act("touch down $x $y")
    try {
      Thread.sleep(holdMs.toLong())
    } finally {
      act("touch up $x $y")
    }
    return buildJsonObject {
      put("x", x)
      put("y", y)
      put("durationMs", holdMs)
    }
  }

  private fun text(request: JsonObject): JsonObject {
    val text = request.string("text") ?: throw IllegalArgumentException("text: `text` is required")
    if (request.boolean("replace") == true) {
      act("key A 1 ctrl")
      act("key DEL")
    }
    // A command is one line, so a line break in the text is the key.
    text.split('\n').forEachIndexed { index, line ->
      if (index > 0) act("key ENTER")
      if (line.isNotEmpty()) act("type $line")
    }
    return buildJsonObject { put("typed", text.length) }
  }

  private fun resize(request: JsonObject): JsonObject {
    val density =
      request.string("density")?.let { name ->
        DENSITIES[name]
          ?: name.removeSuffix("dpi").toDoubleOrNull()
          ?: throw IllegalArgumentException("resize: unknown density $name")
      }
    val suffix = if (density == null) "" else "@${density / DP_DPI}"
    val answer =
      app.command("device ${request.whole("widthDp")}x${request.whole("heightDp")}$suffix")
    require(!failed(answer)) { "apksim: $answer" }
    return buildJsonObject { put("answer", answer) }
  }

  private fun settle(request: JsonObject): JsonObject {
    require(request.string("until") == "still") { "the aglose backend waits only `until: still`" }
    val start = System.nanoTime()
    val maxMs = request.int("ms") ?: request.int("settleMs") ?: STILL_TIMEOUT_MS
    val answer = app.command("settle $maxMs ${request.int("quietMs") ?: STILL_QUIET_MS}")
    return buildJsonObject {
      put("still", answer.startsWith("settled"))
      if (!answer.startsWith("settled")) put("why", answer)
      put("waitedMs", (System.nanoTime() - start) / 1_000_000)
    }
  }

  /** The app's process again; its data is kept unless `keepData` is false. */
  private fun restart(request: JsonObject): JsonObject {
    val keepData = request.boolean("keepData") ?: (request.boolean("clearData") != true)
    val start = System.nanoTime()
    close()
    app = started(fresh = !keepData)
    return buildJsonObject {
      put("reason", "restart")
      put("keptData", keepData)
      put("totalMs", (System.nanoTime() - start) / 1_000_000)
      put("info", info())
    }
  }

  /** A command that does something, refused when apksim's answer says that it did not. */
  private fun act(line: String): JsonObject {
    val answer = app.command(line)
    if (failed(answer)) throw IllegalStateException("apksim: $answer")
    return buildJsonObject { put("answer", answer) }
  }

  private fun emit(message: JsonObject) {
    synchronized(out) {
      out.println(message.toString())
      out.flush()
    }
  }

  companion object {
    private val CLICKABLE = JsonPrimitive("clickable")
    private const val DP_DPI = 160
    private const val MAX_NODES = 10_000
    private const val LONG_PRESS_MS = 600
    private const val SWIPE_MS = 300
    private const val STILL_TIMEOUT_MS = 3_000
    private const val STILL_QUIET_MS = 400

    /** Android's named density qualifiers, in dpi. */
    private val DENSITIES =
      mapOf(
        "ldpi" to 120.0,
        "mdpi" to 160.0,
        "tvdpi" to 213.0,
        "hdpi" to 240.0,
        "xhdpi" to 320.0,
        "xxhdpi" to 480.0,
        "xxxhdpi" to 640.0,
      )

    private val POINT =
      setOf("x", "y", "index", "selector", "text", "textContains", "desc", "descContains") +
        setOf("resourceId", "cls", "clickable")

    /** The commands this backend takes, and each one's fields; anything else is refused by name. */
    private val FIELDS: Map<String, Set<String>> =
      mapOf(
        "info" to emptySet(),
        "ping" to emptySet(),
        "screenshot" to setOf("path"),
        "hierarchy" to emptySet(),
        "find" to POINT - setOf("x", "y", "index"),
        "tap" to POINT,
        "longPress" to POINT + "durationMs",
        "touch" to setOf("action", "x", "y"),
        "scroll" to setOf("x", "y", "vscroll"),
        "swipe" to setOf("x1", "y1", "x2", "y2", "durationMs"),
        "key" to setOf("key", "meta"),
        "back" to emptySet(),
        "text" to setOf("text", "replace"),
        "rotate" to setOf("value"),
        "resize" to setOf("widthDp", "heightDp", "density"),
        "wait" to setOf("until", "ms", "settleMs", "quietMs"),
        "restart" to setOf("keepData", "clearData"),
        "quit" to emptySet(),
      )

    /**
     * Whether an action's [answer] says it failed. apksim has no one mark for that: most failures
     * start `error:`, others with their own words, but every action that worked answers `ok` (or,
     * for `device`, the device).
     */
    internal fun failed(answer: String): Boolean = FAILURES.any {
      answer.startsWith(it, ignoreCase = true)
    }

    private val FAILURES = listOf("error", "unknown", "not found", "no activity", "usage")

    private fun JsonPrimitive.int(): Int = intOrNull ?: content.toDouble().toInt()

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
      (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.number(key: String): Double? =
      (this[key] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.int(key: String): Int? = number(key)?.toInt()

    private fun JsonObject.whole(key: String): Int =
      int(key) ?: throw IllegalArgumentException("`$key` (a number) is required")

    const val LAUNCHER_ENV = "ANDROID_SIMULATOR_AGLOSE_APKSIM"

    fun main(args: List<String>) {
      if (args.isEmpty() || "--help" in args || "-h" in args) return println(USAGE)
      val apk = File(args.first()).absoluteFile
      if (!apk.isFile) fail("no such APK: $apk")
      val apps =
        AgloseApps.load()
          ?: fail(
            "this build has no apksim client. Build with " +
              "-Pandroid-simulator.agloseClient=<apksim-launcher.jar>; see docs/SIMULATOR.md",
          )
      val rest = args.drop(1)
      fun value(flag: String) =
        rest.indexOf(flag).takeIf { it >= 0 }?.let { rest.getOrNull(it + 1) }
      val launcher =
        (value("--apksim") ?: System.getenv(LAUNCHER_ENV))?.let(::File)
          ?: fail("--apksim or $LAUNCHER_ENV names aglose's `apksim` launcher script")
      if (!launcher.canExecute()) fail("not an executable: $launcher")
      // Data slots of its own, so `--fresh` never clears what the person's own apksim runs keep.
      val options =
        listOf("--headless", "--no-autofill", "--data-slots", "androidsimulator") +
          // The simulator's own screen has no system bars, so neither has this one.
          listOf("--status-bar", "off", "--nav-bar", "off") +
          (value("--device")?.let { listOf("--device", it) } ?: emptyList())
      val window = "--window" in rest
      val frames =
        value("--frames")?.let(::File)
          ?: if (window) Files.createTempFile("aglose-frames-", "").toFile() else null
      if (window) frames?.deleteOnExit()
      // The protocol's alone: a library that prints (Skia's, with --window) must not break it.
      val protocol = System.out
      System.setOut(System.err)
      var pump: FramePump? = null
      val bridge =
        AgloseBridge(
          launch = { fresh ->
            val flags = if (fresh) options + "--fresh" else options
            apps.start(launcher, apk, flags, System.err::println)
          },
          onStarted = { app ->
            pump?.close()
            pump = frames?.let { FramePump(app, it, System.err::println) }
          },
          out = protocol,
        )
      try {
        bridge.start(fresh = "--fresh" in rest)
      } catch (e: Exception) {
        fail("the app did not start: ${e.message}")
      }
      if (window) AgloseWindow(bridge, frames!!, apk.nameWithoutExtension).show()
      exitProcess(bridge.run(System.`in`.bufferedReader()))
    }

    private fun fail(message: String): Nothing {
      System.err.println("aglose-bridge: $message")
      exitProcess(ApksimBridge.EXIT_NOT_STARTED)
    }

    private const val USAGE =
      """usage: android-simulator aglose-bridge <app.apk> [--apksim <launcher>] [--device NAME|WxH@D]
                                       [--fresh] [--frames FILE] [--window]

Experimental: run the APK in aglose's apksim (https://github.com/aglose/apksim, not the Android
CLI's `android apksim`) through its JVM client, and speak the simulator's JSON-lines control
protocol on stdio. Needs a build with that client in it (-Pandroid-simulator.agloseClient=<jar>).

--apksim <launcher>  its `apksim` script; or ANDROID_SIMULATOR_AGLOSE_APKSIM
--device NAME        apksim's device: phone (default), tablet, foldable, wear, 411x891@2, ...
--fresh              wipe the app's data first
--frames FILE        write the live screen to FILE, in the desktop window's shared frame format
--window             show the app in the simulator's desktop window"""
  }
}
