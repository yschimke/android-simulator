package ee.schimke.composeai.cli.simulator

import java.io.BufferedReader
import java.io.File
import java.io.PrintStream
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * `android-simulator adb-bridge <apk> [--serial S] [--fresh] [--uninstall]`: installs and starts
 * the APK on a device that adb reaches (Waydroid, an emulator, a phone) and speaks this simulator's
 * JSON-lines control protocol on stdio, as [ApksimBridge] does for apksim.
 *
 * It uses only what adb and the device's own shell have, so nothing else is installed there. A
 * device is somebody's: the settings changed (rotation, size, night mode) are put back at the end,
 * and an app that was already there is never uninstalled.
 */
internal class AdbBridge(
  private val apk: File,
  private val device: AdbDevice,
  /** Clears the app's data before it starts. */
  private val fresh: Boolean = false,
  /** Removes the app at the end, if this installed it. */
  private val uninstall: Boolean = false,
  private val packageName: String =
    requireNotNull(ApkFormFactor.packageOf(apk)) { "cannot read the package of $apk" },
  private val out: PrintStream = System.out,
  private val err: PrintStream = System.err,
  private val bootTimeoutMs: Long = BOOT_TIMEOUT_MS,
) {
  private val log = ApksimLog()
  private var logcat: Process? = null
  private var sdk = 0
  private lateinit var component: String
  private var installedHere = false

  /** Whether the device showed the app in a window of its own at its last start. */
  private var windowed = false

  /** What puts back each setting changed, by its name; the first change of one records it. */
  private val restores = linkedMapOf<String, () -> Unit>()
  private var finished = false

  /** Runs until stdin closes or `quit`; returns the exit status for the process. */
  fun run(input: BufferedReader): Int {
    val ready =
      try {
        launch()
      } catch (e: Exception) {
        err.println("adb-bridge: ${e.message}")
        finish()
        return ApksimBridge.EXIT_NOT_STARTED
      }
    emit(ready)
    for (line in input.lineSequence()) {
      if (line.isBlank()) continue
      val request = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
      if (request == null) {
        err.println("adb-bridge: not a JSON object: $line")
        continue
      }
      val answer = reply(request)
      emit(answer)
      if (request.string("cmd") == "quit" && answer.boolean("ok") == true) break
    }
    finish()
    return 0
  }

  private fun launch(): JsonObject {
    val start = System.nanoTime()
    awaitBoot()
    val bootMs = since(start)
    sdk = property("ro.build.version.sdk").toIntOrNull() ?: 0
    // A sleeping screen draws nothing, and some devices (Waydroid) stop altogether with it.
    device.script("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    val install = System.nanoTime()
    val had = installed()
    val run = device.adb(listOf("install", "-r", "-t", apk.absolutePath), INSTALL_TIMEOUT_MS)
    // Some versions say Failure and exit 0.
    check(run.exit == 0 && "Failure" !in run.text()) { "install failed: ${detail(run)}" }
    installedHere = !had
    val installMs = since(install)
    if (fresh) clearData()
    component = launcherActivity()
    followLog()
    val launchMs = startApp()
    return buildJsonObject {
      put("event", "ready")
      put("backend", BACKEND)
      put("engine", engine())
      put("serial", device.serial)
      put("package", packageName)
      put("activity", component)
      put("sdk", sdk)
      val display = display()
      display["width"]?.let { put("width", it) }
      display["height"]?.let { put("height", it) }
      put("display", display)
      put(
        "startup",
        buildJsonObject {
          put("bootMs", bootMs)
          put("installMs", installMs)
          launchMs?.let { put("launchMs", it) }
          put("totalMs", since(start))
        },
      )
      put("capabilities", capabilities())
    }
  }

  /** Waits for Android to be up: a device can be there for adb long before it can run an app. */
  private fun awaitBoot() {
    val deadline = System.nanoTime() + bootTimeoutMs * 1_000_000
    var said = false
    while (true) {
      val run = device.shell("getprop", "sys.boot_completed")
      if (run.exit == 0 && run.text() == "1") return
      // Nobody can accept the prompt from here, and an unknown serial does not turn up by waiting.
      check("unauthorized" !in run.stderr && "not found" !in run.stderr) { detail(run) }
      check(System.nanoTime() < deadline) {
        "${device.serial} did not finish booting in ${bootTimeoutMs / 1000}s"
      }
      if (!said) err.println("adb-bridge: waiting for ${device.serial} to boot")
      said = true
      Thread.sleep(BOOT_POLL_MS)
    }
  }

  private fun property(name: String): String = device.shell("getprop", name).text()

  private fun engine(): String {
    val model = property("ro.product.model")
    return "Android ${property("ro.build.version.release")}" +
      if (model.isEmpty()) "" else ", $model"
  }

  private fun installed(): Boolean =
    device.shell("pm", "path", packageName).text().startsWith("package:")

  private fun clearData() {
    val run = device.shell("pm", "clear", packageName)
    check(run.exit == 0 && "Success" in run.text()) { "could not clear the data: ${detail(run)}" }
  }

  /** What a launcher starts: a phone's or watch's, or a TV's. */
  private fun launcherActivity(): String =
    listOf("android.intent.category.LAUNCHER", "android.intent.category.LEANBACK_LAUNCHER")
      .firstNotNullOfOrNull { category ->
        device
          .shell(
            "cmd",
            "package",
            "resolve-activity",
            "--brief",
            "-a",
            "android.intent.action.MAIN",
            "-c",
            category,
            packageName,
          )
          .text()
          .lines()
          .last()
          .takeIf { it.startsWith("$packageName/") }
      } ?: error("$packageName has no launcher activity")

  /** Starts the app from nothing; how long until its first frame, as `am` measures it. */
  private fun startApp(): Long? {
    val answer = am(listOf("start", "-W", "-S", "-n", component), LAUNCH_TIMEOUT_MS)
    windowed = fillScreen()
    return TOTAL_TIME.find(answer)?.groupValues?.get(1)?.toLong()
  }

  /**
   * Gives the app the whole screen where the device opens apps in windows, as Waydroid does: such a
   * window keeps its place when the screen turns or changes size, and may end up outside it.
   * Whether the app is in one. The window stays a window, so this never fails a command.
   */
  private fun fillScreen(): Boolean {
    val run = device.script("$APP_AREA; echo $NEXT; am stack list")
    val (area, stacks) = (run.text().split(NEXT) + "").take(2)
    val tasks = AdbWindows.freeform(stacks, packageName)
    val (width, height) = SIZE.find(area)?.destructured ?: return tasks.isNotEmpty()
    for (task in tasks) {
      runCatching {
        sent("am", "task", "resize", "${task.id}", "0", "0", width, height)
        // Android moves a window that would cover the status bar down, and its end off the screen.
        val moved =
          AdbWindows.freeform(device.shell("am", "stack", "list").text(), packageName).firstOrNull {
            it.id == task.id
          }
        if (moved != null && (moved.left != 0 || moved.top != 0)) {
          sent("am", "task", "resize", "${task.id}", "${moved.left}", "${moved.top}", width, height)
        }
      }
        .onFailure {
          err.println("adb-bridge: the app's window does not fill the screen: ${it.message}")
        }
    }
    return tasks.isNotEmpty()
  }

  /**
   * The app's own log lines, from now on, to stderr and [log]. By its uid, not its process, so a
   * crash and the process after it are there, and nobody else's lines are read from the device.
   */
  private fun followLog() {
    val uid =
      UID.find(device.shell("dumpsys", "package", packageName).text())?.groupValues?.get(1)?.toInt()
    if (uid == null) {
      err.println("adb-bridge: no uid for $packageName, so no log")
      return
    }
    val names = uidNames(uid)
    val since = device.shell("date", "+%m-%d %H:%M:%S.000").text()
    // As it is: `adb logcat` quotes its arguments for the device itself, unlike `adb shell`.
    val process = device.start("logcat", "-v", "threadtime", "-v", "uid", "-T", since)
    logcat = process
    thread(isDaemon = true, name = "adb-logcat") {
      runCatching {
        process.inputStream.bufferedReader().forEachLine { line ->
          val own = appLine(line, names)
          if (own != null) {
            err.println(own)
            log.append(own)
          } else if (line.startsWith("logcat: ")) err.println("adb-bridge: $line")
        }
      }
    }
  }

  private fun capabilities(): JsonObject = buildJsonObject {
    putJsonArray("commands") { supported().sorted().forEach { add(it) } }
    putJsonArray("limits") {
      add("Android ${property("ro.build.version.release")} (API $sdk), whatever this device runs")
      add("native libraries for ${property("ro.product.cpu.abilist").replace(",", ", ")} only")
      add("typed text is ASCII only")
      add("one finger, and no sound in the browser")
      if (windowed) add("this device shows apps in windows: the app's is sized to the screen")
    }
  }

  /** The commands this Android version's shell can carry out. */
  private fun supported(): Set<String> =
    FIELDS.keys.filterTo(mutableSetOf()) { cmd -> sdk >= (SINCE[cmd] ?: 0) }

  /** Ends the app and puts the device back as it was. Once, whoever asks first. */
  @Synchronized
  internal fun finish() {
    if (finished) return
    finished = true
    logcat?.destroy()
    if (::component.isInitialized) runCatching { device.shell("am", "force-stop", packageName) }
    restores.values.forEach { runCatching(it) }
    if (uninstall && installedHere) runCatching { device.adb(listOf("uninstall", packageName)) }
  }

  /** The reply to one request: `{"id", "ok": true, "result"}` or `{"id", "ok": false, "error"}`. */
  internal fun reply(request: JsonObject): JsonObject {
    val result = runCatching { handle(request) }
    return buildJsonObject {
      request["id"]?.let { put("id", it) }
      put("ok", result.isSuccess)
      result.onSuccess { put("result", it) }.onFailure { put("error", it.message ?: "$it") }
    }
  }

  private fun handle(request: JsonObject): JsonObject {
    val cmd = requireNotNull(request.string("cmd")) { "`cmd` is required" }
    checkFields(cmd, request)
    return when (cmd) {
      "ping" -> buildJsonObject { put("pong", true) }
      "info" -> info()
      "screenshot" -> screenshot(request)
      "hierarchy" -> hierarchy(request)
      "find" -> nodes().filter { it.matches(selectorOf(request)) }.let(::nodesResult)
      "tap" -> tap(request)
      "longPress" -> longPress(request)
      "touch" -> touch(request)
      "swipe" -> swipe(request)
      "key" -> key(request)
      "back" -> buildJsonObject { put("via", sent("input", "keyevent", "KEYCODE_BACK")) }
      "text" -> typeText(request)
      "rotate" -> rotate(request)
      "resize" -> resize(request)
      "display" -> display()
      "uimode" -> uimode(request)
      "permissions" -> permissions(request)
      "startActivity" -> amResult(listOf("start", "-W") + intentOf(request)).also { fillScreen() }
      "broadcast" -> amResult(listOf("broadcast") + intentOf(request))
      "forceStop" -> amResult(listOf("force-stop", packageName))
      "logcat" -> logcat(request)
      "wait" -> wait(request)
      "restart" -> restart(request)
      "quit" -> buildJsonObject { put("quit", "the app is stopped") }
      // What is not mapped: `{"cmd":"adb","args":["shell","dumpsys","window"]}`.
      "adb" -> adb(request)
      else -> error("unknown command: $cmd (the adb backend has ${supported().joinToString()})")
    }
  }

  private fun checkFields(cmd: String, request: JsonObject) {
    val fields = FIELDS[cmd] ?: return // An unknown command is answered by name later.
    SINCE[cmd]?.let { require(sdk >= it) { "$cmd: needs API $it, and this device has $sdk" } }
    val unsupported = request.keys - ENVELOPE - fields
    require(unsupported.isEmpty()) {
      "$cmd: the adb backend does not take ${unsupported.sorted().joinToString()}"
    }
    request["display"]?.let {
      require((it as? JsonPrimitive)?.contentOrNull == "0") {
        "$cmd: the adb backend has one display, 0 (not $it)"
      }
    }
  }

  private fun info(): JsonObject = buildJsonObject {
    put("backend", BACKEND)
    put("serial", device.serial)
    put("package", packageName)
    put("activity", component)
    put("sdk", sdk)
    put("running", device.shell("pidof", packageName).text().isNotEmpty())
    val display = display()
    display["width"]?.let { put("width", it) }
    display["height"]?.let { put("height", it) }
    put("display", display)
  }

  private fun screenshotBytes(): ByteArray {
    val run = device.adb(listOf("exec-out", "screencap", "-p"))
    check(run.exit == 0 && run.stdout.size >= PNG_HEADER) { "screenshot: ${detail(run)}" }
    return run.stdout
  }

  private fun screenshot(request: JsonObject): JsonObject {
    val bytes = screenshotBytes()
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    if (request.string("ifNoneMatch") == digest) {
      return buildJsonObject {
        put("unchanged", true)
        put("digest", digest)
      }
    }
    val (width, height) = ApksimBridge.pngSize(bytes)
    val path = request.string("path")?.let { File(it).absoluteFile }
    path?.writeBytes(bytes)
    return buildJsonObject {
      put("width", width)
      put("height", height)
      put("digest", digest)
      put("codec", "png") // Whatever `format` asked for: `screencap` makes no other.
      if (path != null) put("path", path.path)
      else put("png", Base64.getEncoder().encodeToString(bytes))
    }
  }

  private fun nodes(): List<ApksimBridge.Node> {
    // The old file goes first: a failed dump exits 0 and leaves it to be read as the new one.
    val run =
      device.script(
        "rm -f $DUMP; uiautomator dump $DUMP >&2; cat $DUMP && rm -f $DUMP",
        DUMP_TIMEOUT_MS,
      )
    check(run.exit == 0) { "the device gave no UI tree: ${run.stderr.trim()}" }
    return UiAutomatorDump.nodes(run.stdout)
  }

  private fun nodesResult(nodes: List<ApksimBridge.Node>) = buildJsonObject {
    put("count", nodes.size)
    put("nodes", JsonArray(nodes.map { it.toJson() }))
  }

  private fun hierarchy(request: JsonObject): JsonObject {
    val nodes = nodes()
    val result = buildJsonObject { put("nodes", JsonArray(nodes.map { it.toJson() })) }
    val path = request.string("path")?.let { File(it).absoluteFile } ?: return result
    path.writeText(result.toString())
    return buildJsonObject {
      put("path", path.path)
      put("count", nodes.size)
    }
  }

  /** `x`,`y`, or the center of the `index`th node that the selector matches. */
  private fun point(request: JsonObject): Triple<Int, Int, ApksimBridge.Node?> {
    val x = request.number("x")
    val y = request.number("y")
    if (x != null && y != null) return Triple(x.toInt(), y.toInt(), null)
    val selector = selectorOf(request)
    require(selector.isNotEmpty()) {
      "`x`,`y` or a selector (text, desc, resourceId, …) is required"
    }
    val index = request.number("index")?.toInt() ?: 0
    val matches = nodes().filter { it.matches(selector) }
    val node =
      requireNotNull(matches.getOrNull(index)) {
        "no node matches $selector" + if (matches.isEmpty()) "" else " at index $index"
      }
    return Triple(node.centerX, node.centerY, node)
  }

  private fun selectorOf(request: JsonObject) = ApksimBridge.selectorOf(request, BACKEND)

  private fun tap(request: JsonObject): JsonObject {
    val (x, y, node) = point(request)
    sent("input", "tap", "$x", "$y")
    return pointResult(x, y, node)
  }

  private fun longPress(request: JsonObject): JsonObject {
    val (x, y, node) = point(request)
    val ms = request.number("durationMs")?.toInt() ?: LONG_PRESS_MS
    // A swipe that goes nowhere is a finger held down.
    sent("input", "swipe", "$x", "$y", "$x", "$y", "$ms")
    return JsonObject(pointResult(x, y, node) + ("durationMs" to JsonPrimitive(ms)))
  }

  private fun pointResult(x: Int, y: Int, node: ApksimBridge.Node?) = buildJsonObject {
    put("x", x)
    put("y", y)
    node?.let { put("node", it.toJson()) }
  }

  /** One step of a finger, at the time it arrives. */
  private fun touch(request: JsonObject): JsonObject {
    val action = request.string("action")
    require(action in TOUCH_ACTIONS) {
      "touch: `action` is ${TOUCH_ACTIONS.joinToString()}: the adb backend has one finger"
    }
    val finger = (request["pointers"] as? JsonArray)?.firstOrNull() as? JsonObject ?: request
    val x = finger.number("x")?.toInt()
    val y = finger.number("y")?.toInt()
    require(x != null && y != null) { "touch: `x` and `y` are required" }
    sent("input", "motionevent", action!!.uppercase(), "$x", "$y")
    return pointResult(x, y, null)
  }

  private fun swipe(request: JsonObject): JsonObject {
    val points =
      listOf("x1", "y1", "x2", "y2").map { key ->
        requireNotNull(request.number(key)) { "swipe: `$key` is required" }.toInt().toString()
      }
    val ms = request.number("durationMs")?.toInt() ?: SWIPE_MS
    sent("input", "swipe", *points.toTypedArray(), "$ms")
    return buildJsonObject { put("durationMs", ms) }
  }

  private fun key(request: JsonObject): JsonObject {
    val keys =
      when (val key = request["key"]) {
        is JsonArray -> key.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(key.contentOrNull)
        else -> emptyList()
      }
    require(keys.isNotEmpty()) { "key: `key` is required" }
    val names = keys.map(::keyName)
    val long = if (request.boolean("longPress") == true) listOf("--longpress") else emptyList()
    sent("input", "keyevent", *(long + names).toTypedArray())
    return buildJsonObject {
      putJsonArray("keys") { keys.forEach { add(it) } }
      if (long.isNotEmpty()) put("longPress", true)
    }
  }

  private fun typeText(request: JsonObject): JsonObject {
    val value = requireNotNull(request.string("text")) { "text: `text` is required" }
    // `input text` has no key for the rest, and stops at the first one or types nothing.
    require(value.all { it in ' '..'~' || it == '\n' }) {
      "text: the adb backend types ASCII only, which `$value` is not"
    }
    val replace = request.boolean("replace") == true
    if (replace) clearField()
    for (part in typed(value)) {
      if (part == "\n") sent("input", "keyevent", "KEYCODE_ENTER") else sent("input", "text", part)
    }
    return buildJsonObject {
      put("text", value)
      if (replace) put("cleared", "keys")
    }
  }

  /** Deletes the focused field's text both ways from the cursor, wherever that is. */
  private fun clearField() {
    val length = nodes().firstOrNull { it.focused }?.text?.length ?: return
    require(length <= MAX_CLEARED) { "text: too long to replace over adb ($length characters)" }
    if (length == 0) return
    val keys = List(length) { "KEYCODE_DEL" } + List(length) { "KEYCODE_FORWARD_DEL" }
    sent("input", "keyevent", *keys.toTypedArray())
  }

  private fun rotate(request: JsonObject): JsonObject {
    request.string("value")?.let { value ->
      val degrees =
        when (value.lowercase()) {
          "portrait" -> if (naturallyWide()) 90 else 0
          "landscape" -> if (naturallyWide()) 0 else 90
          else -> value.toIntOrNull()
        }
      require(degrees != null && degrees in setOf(0, 90, 180, 270)) {
        "rotate: `value` is 0, 90, 180, 270, portrait or landscape, not $value"
      }
      setting("accelerometer_rotation", "0")
      setting("user_rotation", "${degrees / 90}")
      awaitRotation(degrees)
      fillScreen()
    }
    return display()
  }

  /**
   * Whether the screen is wider than it is high when it is not turned, as a tablet's or TV's is.
   */
  private fun naturallyWide(): Boolean =
    SIZE.findAll(sent("wm", "size")).lastOrNull()?.destructured?.let { (width, height) ->
      width.toInt() > height.toInt()
    } ?: false

  /** The screen turns a moment after the setting; an app that fixes its orientation may stop it. */
  private fun awaitRotation(degrees: Int) {
    val deadline = System.nanoTime() + TURN_TIMEOUT_MS * 1_000_000
    while (lastNumber(device.script(TURN).text()) != degrees / 90 && System.nanoTime() < deadline) {
      Thread.sleep(TURN_POLL_MS)
    }
  }

  /** Changes a `system` setting, to be put back at the end. */
  private fun setting(name: String, value: String) {
    val before = sent("settings", "get", "system", name)
    restoring(name) {
      if (before == "null") sent("settings", "delete", "system", name)
      else sent("settings", "put", "system", name, before)
    }
    sent("settings", "put", "system", name, value)
  }

  private fun restoring(name: String, restore: () -> Unit) {
    restores.getOrPut(name) { restore }
  }

  private fun resize(request: JsonObject): JsonObject {
    val density = lastNumber(sent("wm", "density"))
    checkNotNull(density) { "resize: the device did not say its density" }
    val (width, height) =
      listOf("widthDp", "heightDp").map { key ->
        val dp = request.number(key)
        require(dp != null && dp > 0) { "resize: `$key` is required" }
        (dp * density / DP).roundToInt()
      }
    val before = OVERRIDE_SIZE.find(sent("wm", "size"))?.groupValues?.get(1) ?: "reset"
    restoring("size") { sent("wm", "size", before) }
    sent("wm", "size", "${width}x$height")
    fillScreen()
    return display()
  }

  /** The display's size as it is turned now, its density (pixels a dp) and night mode. */
  private fun display(): JsonObject {
    val run =
      device.script(
        "wm size; echo $NEXT; wm density; echo $NEXT; cmd uimode night; echo $NEXT; $TURN",
      )
    val (size, density, night, turn) = (run.text().split(NEXT) + List(4) { "" }).take(4)
    val rotation = lastNumber(turn)
    return buildJsonObject {
      SIZE.findAll(size).lastOrNull()?.destructured?.let { (width, height) ->
        val sideways = rotation == 1 || rotation == 3
        put("width", (if (sideways) height else width).toInt())
        put("height", (if (sideways) width else height).toInt())
      }
      rotation?.let { put("rotation", it * 90) }
      lastNumber(density)?.let {
        put("densityDpi", it)
        put("density", it / DP)
      }
      put("night", "Night mode: yes" in night)
    }
  }

  private fun uimode(request: JsonObject): JsonObject {
    request.string("night")?.let { night ->
      require(night in setOf("yes", "no", "auto")) { "uimode: `night` is yes, no or auto" }
      val before = sent("cmd", "uimode", "night").substringAfter("Night mode: ").trim()
      restoring("night") { sent("cmd", "uimode", "night", before) }
      sent("cmd", "uimode", "night", night)
    }
    return display()
  }

  /** `grant` and `deny` runtime permissions, by name; Android stops the app when one is taken. */
  private fun permissions(request: JsonObject): JsonObject {
    for ((field, verb) in listOf("grant" to "grant", "deny" to "revoke")) {
      for (name in names(request[field])) {
        sent("pm", verb, packageName, if ('.' in name) name else "android.permission.$name")
      }
    }
    val states =
      PERMISSION.findAll(device.shell("dumpsys", "package", packageName).text()).associate {
        it.groupValues[1] to JsonPrimitive(if (it.groupValues[2] == "true") "granted" else "denied")
      }
    return buildJsonObject { put("permissions", JsonObject(states)) }
  }

  private fun names(value: JsonElement?): List<String> =
    when (value) {
      null -> emptyList()
      is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
      is JsonPrimitive -> listOfNotNull(value.contentOrNull)
      else -> throw IllegalArgumentException("permissions: names, not $value")
    }

  private fun intentOf(request: JsonObject) = ApksimBridge.intentArgs(request) { packageName }

  private fun amResult(args: List<String>) = buildJsonObject { put("am", am(args)) }

  private fun am(args: List<String>, timeoutMs: Long = AdbDevice.COMMAND_TIMEOUT_MS): String {
    val run = device.shell("am", *args.toTypedArray(), timeoutMs = timeoutMs)
    // `am` exits 0 for an activity that is not there, saying so.
    check(run.exit == 0 && !AM_ERROR.containsMatchIn(run.text() + "\n" + run.stderr)) {
      "am ${args.first()}: ${detail(run)}"
    }
    return run.text()
  }

  private fun logcat(request: JsonObject): JsonObject {
    val op = request.string("op") ?: "dump"
    require(op == "dump" || op == "clear") { "logcat: `op` is dump or clear, not $op" }
    return if (op == "clear") log.clear() else log.dump(request)
  }

  private fun wait(request: JsonObject): JsonObject {
    val ms = request.number("ms")?.toLong()
    val start = System.nanoTime()
    if ("until" !in request) {
      require(ms != null && ms >= 0) { "wait: `ms` or `until: still` is required" }
      Thread.sleep(ms)
      return buildJsonObject { put("waitedMs", ms) }
    }
    require(request.string("until") == "still") { "the adb backend waits only `until: still`" }
    val quietMs = request.number("quietMs")?.toLong() ?: STILL_QUIET_MS
    val timeoutMs = ms ?: request.number("settleMs")?.toLong() ?: STILL_TIMEOUT_MS
    var last = screenshotBytes()
    var changedAt = since(start)
    var still = false
    while (!still && since(start) < timeoutMs) {
      Thread.sleep(STILL_POLL_MS)
      val next = screenshotBytes()
      if (!next.contentEquals(last)) {
        last = next
        changedAt = since(start)
      } else still = since(start) - changedAt >= quietMs
    }
    return buildJsonObject {
      put("still", still)
      put("waitedMs", since(start))
    }
  }

  private fun restart(request: JsonObject): JsonObject {
    val keepData = request.boolean("keepData") ?: (request.boolean("clearData") != true)
    val start = System.nanoTime()
    if (!keepData) clearData()
    val launchMs = startApp()
    val settled =
      if (request.boolean("settle") == false) null
      else wait(buildJsonObject { put("until", "still") })
    return buildJsonObject {
      put("reason", "restart")
      put("keptData", keepData)
      launchMs?.let { put("startMs", it) }
      settled?.let { put("settle", it) }
      put("totalMs", since(start))
    }
  }

  private fun adb(request: JsonObject): JsonObject {
    val args = (request["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    require(!args.isNullOrEmpty()) { "adb: `args` (an array of strings) is required" }
    val run = device.adb(args)
    return buildJsonObject {
      put("exit", run.exit)
      put("stdout", run.text())
      if (run.stderr.isNotBlank()) put("stderr", run.stderr.trim())
    }
  }

  /** Runs a command of the device's shell that has to work; what it printed. */
  private fun sent(vararg args: String): String {
    val run = device.shell(*args)
    // `input` and `settings` print the exception that stopped them, and some versions exit 0.
    check(run.exit == 0 && !run.stderr.startsWith("Error") && "Exception" !in run.stderr) {
      "${args.take(2).joinToString(" ")}: ${detail(run)}"
    }
    return run.text()
  }

  private fun detail(run: AdbDevice.Run): String =
    run.stderr.ifBlank { run.text() }.trim().ifEmpty { "exit ${run.exit}" }

  @Synchronized
  private fun emit(message: JsonObject) {
    out.println(message.toString())
    out.flush()
  }

  companion object {
    const val BACKEND = "adb"
    private const val BOOT_TIMEOUT_MS = 180_000L
    private const val BOOT_POLL_MS = 1_000L
    private const val INSTALL_TIMEOUT_MS = 300_000L
    private const val LAUNCH_TIMEOUT_MS = 120_000L
    private const val DUMP_TIMEOUT_MS = 60_000L
    private const val LONG_PRESS_MS = 600
    private const val SWIPE_MS = 300
    private const val STILL_QUIET_MS = 400L // Stillness.DEFAULT_QUIET_MS
    private const val STILL_TIMEOUT_MS = 3_000L // Stillness.DEFAULT_TIMEOUT_MS
    private const val STILL_POLL_MS = 100L
    private const val MAX_CLEARED = 1_000
    private const val PNG_HEADER = 24
    private const val DP = 160.0
    private const val NEXT = "-- next --"
    private const val DUMP = "/data/local/tmp/android-simulator-ui.xml"

    /** The display's rotation, in quarter turns. */
    private const val TURN = "dumpsys window displays | grep -m1 -oE 'mCurrentRotation=[A-Z_0-9]+'"

    private const val TURN_TIMEOUT_MS = 2_000L
    private const val TURN_POLL_MS = 50L

    /** The part of the display that apps get: without a navigation bar. */
    private const val APP_AREA = "dumpsys window displays | grep -m1 -oE 'app=[0-9]+x[0-9]+'"

    private val TOUCH_ACTIONS = setOf("down", "move", "up", "cancel")
    private val TOTAL_TIME = Regex("""TotalTime: (\d+)""")
    private val AM_ERROR = Regex("""(?m)^(Error|Exception|java\.lang\.)""")
    private val UID = Regex("""\b(?:userId|appId)=(\d+)""")
    private val SIZE = Regex("""(\d+)x(\d+)""")
    private val OVERRIDE_SIZE = Regex("""Override size: (\d+x\d+)""")
    private val PERMISSION = Regex("""(?m)^\s+([\w.]+): granted=(true|false), flags=""")
    private val SELECTOR = ApksimBridge.SELECTOR_KEYS
    private val POINT = setOf("x", "y", "index", "selector") + SELECTOR
    private val ENVELOPE = setOf("cmd", "id", "device")

    /** The API level whose shell first has what a command needs; the others need nothing new. */
    private val SINCE = mapOf("touch" to 30, "uimode" to 29)

    /** The request fields each command takes here. Any other is refused, never ignored. */
    private val FIELDS: Map<String, Set<String>> =
      mapOf(
        "ping" to emptySet(),
        "info" to setOf("display"),
        "screenshot" to setOf("path", "display", "format", "quality", "ifNoneMatch"),
        "hierarchy" to setOf("path", "flat"),
        "find" to setOf("selector") + SELECTOR,
        "tap" to POINT,
        "longPress" to POINT + "durationMs",
        "touch" to setOf("action", "x", "y", "pointers", "pointerIndex", "display", "t", "history"),
        "swipe" to setOf("x1", "y1", "x2", "y2", "durationMs"),
        "key" to setOf("key", "longPress"),
        "back" to setOf("display"),
        "text" to setOf("text", "replace"),
        "rotate" to setOf("value"),
        "resize" to setOf("widthDp", "heightDp"),
        "display" to setOf("display"),
        "uimode" to setOf("night"),
        "permissions" to setOf("grant", "deny"),
        "startActivity" to ApksimBridge.INTENT_FIELDS + "display",
        "broadcast" to ApksimBridge.INTENT_FIELDS,
        "forceStop" to emptySet(),
        "logcat" to ApksimLog.FIELDS,
        "wait" to setOf("until", "ms", "settleMs", "quietMs", "display"),
        "restart" to setOf("keepData", "clearData", "settle"),
        "quit" to emptySet(),
        "adb" to setOf("args"),
      )

    private fun since(start: Long) = (System.nanoTime() - start) / 1_000_000

    private fun lastNumber(text: String): Int? =
      Regex("""\d+""").findAll(text).lastOrNull()?.value?.toIntOrNull()?.let {
        // `ROTATION_90`, which newer versions print for `1`.
        if ("ROTATION_" in text) it / 90 else it
      }

    /** A key as `input` names it: `BACK` and `KEYCODE_BACK` alike. */
    internal fun keyName(key: String): String {
      require(key.matches(Regex("""\w+"""))) { "key: the adb backend has no key `$key`" }
      return if (key.startsWith("KEYCODE_") || key.all(Char::isDigit)) key else "KEYCODE_$key"
    }

    /**
     * [value] as `input text` arguments: it reads `%s` as a space, and takes no other way to write
     * one; a `%s` of the text's own is sent in two halves. A new line is a key, on its own.
     */
    internal fun typed(value: String): List<String> =
      value.split(Regex("""(?=\n)|(?<=\n)|(?<=%)(?=s)""")).filter(String::isNotEmpty).map {
        it.replace(" ", "%s")
      }

    /** How a log line writes an app's uid: `10125`, or `u0_a125`. */
    internal fun uidNames(uid: Int): Set<String> {
      val app = uid % PER_USER
      return setOf("$uid", "u${uid / PER_USER}_a${app - FIRST_APP}")
    }

    private const val PER_USER = 100_000
    private const val FIRST_APP = 10_000

    /** `12-24 12:03:35.981 u0_a125 2356 2356 I tag: message`, with the date and time apart. */
    private val UID_LINE = Regex("""(\S+ \S+)\s+(\S+)(\s+\d+\s+\d+ .*)""")

    /** [line] without its uid, as `threadtime` has it, if that uid is one of [names]. */
    internal fun appLine(line: String, names: Set<String>): String? =
      UID_LINE.matchEntire(line)?.destructured?.let { (time, uid, rest) ->
        if (uid in names) time + rest else null
      }

    /** `adb-bridge <apk> [--serial S] [--fresh] [--uninstall]`. */
    fun main(args: List<String>) {
      if (args.isEmpty() || "--help" in args || "-h" in args) return println(USAGE)
      val bridge =
        try {
          val launch = AdbLaunch.parse(args)
          AdbBridge(launch.apk, AdbDevice.find(launch.serial), launch.fresh, launch.uninstall)
        } catch (e: Exception) {
          System.err.println("adb-bridge: ${e.message}")
          exitProcess(ApksimBridge.EXIT_NOT_STARTED)
        }
      // Stopped by a signal, the device is put back all the same.
      Runtime.getRuntime().addShutdownHook(Thread(bridge::finish))
      exitProcess(bridge.run(System.`in`.bufferedReader()))
    }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull

    private const val USAGE =
      """usage: android-simulator adb-bridge <app.apk> [--serial S] [--fresh] [--uninstall]

Install and start the APK on a device that adb reaches (Waydroid, an emulator, a phone) and speak
the simulator's JSON-lines control protocol on stdio: a `ready` event, whose `capabilities` list the
commands this device answers, then one reply per request. {"cmd":"adb","args":[...]} runs any other
adb command on it. `android-simulator <app.apk> --backend adb` starts this.

--serial S    the device, as `adb devices` names it; default ANDROID_SERIAL, or the only one
--fresh       clear the app's data first
--uninstall   remove the app at the end, unless the device had it before

At the end the app is stopped, and the rotation, size and night mode it was given are put back."""
  }
}
