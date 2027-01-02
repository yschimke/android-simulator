package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApkDwfExtractor
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.ApksimBridge
import ee.schimke.composeai.cli.simulator.JailProxy
import ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment
import ee.schimke.composeai.cli.simulator.SimulatorRuntimeSupport
import ee.schimke.composeai.cli.simulator.flagValuesAll
import ee.schimke.composeai.io.composeAiCacheDir
import ee.schimke.composeai.simulator.Findings
import ee.schimke.composeai.simulator.scenario.ScenarioPhoneSteps
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * `android-simulator aglose-bridge <apk>`: runs the APK in aglose's apksim, through that project's
 * JVM client, and speaks this simulator's JSON-lines control protocol on stdio, as [ApksimBridge]
 * does for the Android CLI's `android apksim`. The two apksims are unrelated.
 *
 * An experiment, to try the client as a real user of it: `compare --with aglose` runs on it, and
 * `--window` shows the app in the simulator's own desktop window.
 */
internal class AgloseBridge(
  /** Starts the app, with these options besides its own. */
  private val launch:
    (fresh: Boolean, options: List<String>, log: (AgloseApp.LogLine) -> Unit) -> AgloseApp,
  private val out: PrintStream = System.out,
  private val err: PrintStream = System.err,
  /** The app is a car's: its Car App Library service is shown, as a car's host would. */
  private val car: Boolean = false,
  /** What the app ending by itself does: the bridge exits with it. */
  private val onAppExit: (Int) -> Unit = { exitProcess(it) },
  /** Called with each app started, the one a `restart` starts too: the live frames' source. */
  private val onStarted: (AgloseApp) -> Unit = {},
  /** Whether the app is started with [AgloseGoogle.PLUGIN]. */
  private val playServices: Boolean = false,
  /** Whether `http` has what the app sends from its start, as `--inspect-network` asks. */
  private val inspectNetwork: Boolean = false,
  /** apksim's `--clock` and `--timezone` for the first start. */
  time: String? = null,
  timeZone: String? = null,
  /** The packages on the device in the order they were given, when there are several. */
  packages: List<String> = emptyList(),
  /** The APK that [launch] starts, for `update` and `reload` to replace. */
  private val reload: AgloseReload? = null,
  /** A watch or a television: a `resize` keeps it one. */
  private val kept: Boolean = false,
  /** The rules of `--findings` and `--findings-ignore`. */
  rules: String? = null,
  rulesOff: String? = null,
  /** `--detect-leaks`: closed activities that the app keeps are looked for all along. */
  private val detectLeaks: Boolean = false,
  /**
   * The app is started again, its data kept, when it ends by itself. Without a home screen to open
   * it from ([launcher]) it also comes back to the front when Back leaves it.
   */
  private val relaunch: Boolean = false,
  /** `--launcher`: the device's own screens are behind the app. */
  private val launcher: Boolean = false,
  /** An app that ran for less than this ended as it started, and would again. */
  private val relaunchAfterMs: Long = 2_000,
  /** `--privacy-canaries`, and the APK that `privacy` names SDKs from. */
  private val canaries: Boolean = false,
  /** With them, a `--location` of the person's own instead of the marked one. */
  private val ownPlace: Boolean = false,
  private val apk: File? = null,
  /** What the device is like before the app's first screen, on each start: `--state`. */
  private val state: List<AgloseState.Entry> = emptyList(),
  /** The activity that `--activity` names, when not the launcher one. */
  private val activity: String? = null,
  /**
   * Whether an app with a [state] can be started without a screen first. A car's, a watch face's
   * and one in the watch's launcher cannot: they get it once they show.
   */
  private val holds: Boolean = true,
  /** `--audio`, and whether apksim itself plays on this computer's speakers. */
  soundMode: String = AgloseAudio.MUTE,
  soundIsNative: Boolean = false,
  /** `--audio-record`. */
  soundFile: File? = null,
  /** Whether the app has a microphone that takes sound: [AgloseMicrophone.takes]. */
  hasMicrophone: Boolean = false,
  /** Whether the app has our `host` plugin, whose lines [AgloseHost.heard] reads. */
  private val hostEvents: Boolean = false,
  /** What kind of device it is, for its control panels. */
  private val panels: AgloseControls.Device = AgloseControls.Device(car = car),
) {
  /** What was launched: the app, or the device when several are installed on it. */
  private lateinit var launched: AgloseApp

  /** The app that the request at hand names, on the thread that answers it. */
  private val named = ThreadLocal<AgloseApp>()
  private val app: AgloseApp
    get() = named.get() ?: launched

  private val others = AgloseOtherApps(packages, event = ::emit, up = ::up) { launched }

  /** What is read from an app by its own numbering of it, so each app's apart. */
  private inner class Read(pkg: String, view: () -> AgloseApp) {
    val ui = AgloseUi(view)
    // Each numbers its own exchanges, so the event says whose this one is.
    val http = AgloseHttp({ emit(JsonObject(it + AgloseOtherApps.device(pkg))) }, view)
    val inspect = AgloseInspect(view)
    val reader =
      AgloseScreenReader({ emit(JsonObject(it + AgloseOtherApps.device(pkg))) }, ::byId, view)
    val focus = AgloseFocus(::tree, ::byId, view)
    val leaks =
      AgloseLeaks(
        { emit(JsonObject(it + AgloseOtherApps.device(pkg))) },
        auto = detectLeaks,
        app = view,
      )
  }

  /** By package; the launch's own app has the empty one when it is alone. */
  private val reads = ConcurrentHashMap<String, Read>()

  private fun read(pkg: String): Read =
    reads.computeIfAbsent(pkg) { Read(pkg) { if (pkg.isEmpty()) launched else others.app(pkg) } }

  /** Another app of the device runs, for the first time or again. */
  private fun up(pkg: String) {
    val first = !reads.containsKey(pkg)
    val read = read(pkg)
    read.ui.started(others.app(pkg))
    read.reader.started(others.app(pkg))
    read.http.started(record = first && inspectNetwork)
    read.inspect.started()
  }

  private val log = AgloseLog()
  private val errors = AgloseErrors { app }
  private val findings = AgloseFindings(rules, rulesOff, ::emit) { app }

  private val signIns =
    AgloseSignIns({
      log.add(it, run)
      errors.logged(it)
    }) {
      launched
    }

  /** Of the app that runs now. */
  @Volatile private var run = AgloseLog.Run()

  private val entries = AgloseLogEntries {
    errors.logged(it)
    findings.logged(it)
  }

  /** Follows the control panels, once a client has asked for them. */
  private val panelWatcher by lazy {
    thread(isDaemon = true, name = "aglose-controls") {
      between(AgloseControls.EVERY_MS, "controls", controls::watching) { controls.look() }
    }
  }

  /** Judges each screen the app comes to, between requests, once a rule asks for it. */
  private val watcher by lazy {
    thread(isDaemon = true, name = "aglose-findings") {
      between(AgloseFindings.EVERY_MS, "findings", findings::watching) { findings.look() }
    }
  }

  /** [look]s at the app every so often, when no request is being answered. */
  private fun between(everyMs: Long, what: String, watching: () -> Boolean, look: () -> Unit) {
    while (!ended) {
      Thread.sleep(everyMs)
      if (!watching() || !turn.tryLock()) continue
      try {
        if (!ended) look()
      } catch (_: IOException) {
        // The app is ending, or none is in front.
      } catch (e: RuntimeException) {
        err.println("aglose-bridge: $what: $e")
      } finally {
        turn.unlock()
      }
    }
  }

  /** Starts the app, on the data saved in [from] when there is one, and says `ready`. */
  fun start(fresh: Boolean, from: String? = null) {
    // This start's alone: a `restart` keeps the app's own data since, or clears it.
    opened(
      fresh,
      more = from?.let { listOf(AgloseSnapshots.FROM, it) }.orEmpty(),
      record = inspectNetwork,
    )
    emit(
      JsonObject(
        info() +
          buildJsonObject {
            put("event", "ready")
            put("backend", "aglose")
            // What it answers, as every backend may say: see `docs/SIMULATOR.md`.
            putJsonObject("capabilities") {
              putJsonArray("commands") { FIELDS.keys.forEach { add(it) } }
            }
          },
      ),
    )
    if (findings.watching()) watcher
    if (detectLeaks) {
      thread(isDaemon = true, name = "aglose-detect-leaks") {
        between(AgloseLeaks.EVERY_MS, "leaks", { true }) {
          for (read in reads.values) read.leaks.look()
        }
      }
    }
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
    turn.withLock {
      ended = true
      close()
      audio.close()
      microphone.close()
      bluetooth.close()
      signIns.close()
    }
    return 0
  }

  /**
   * Held for a request, a window's too, and by an edit's own reload while it starts the app again.
   */
  private val turn = ReentrantLock()
  @Volatile private var ended = false

  /** `--live`: the sources changed. The app answers requests until the build is done. */
  fun edited() {
    val done = runCatching {
      val replacing = replacing()
      val built = replacing.build()
      turn.withLock {
        check(!ended) { "the launch has ended" }
        replacing.reload(JsonObject(emptyMap()), built) { keep, why -> restart(keep, reason = why) }
      }
    }
    done.exceptionOrNull()?.let { err.println("aglose-bridge: reload failed: ${it.message}") }
    emit(AgloseReload.event(done))
  }

  fun close() {
    val old = launched
    media.finish("quit")
    screen.close()
    retired = old
    old.close()
  }

  /** The app whose exit is this bridge's doing, not its own. */
  @Volatile private var retired: AgloseApp? = null

  /**
   * Starts the app and gives it its [state]: its process first, with no activity, so that the first
   * screen finds the device as the state says. `Application.onCreate` has run by then.
   */
  private fun opened(
    fresh: Boolean,
    activity: Boolean = true,
    more: List<String> = emptyList(),
    record: Boolean = false,
  ) {
    val waits = activity && holds && state.isNotEmpty()
    launched = started(fresh, activity && !waits, more)
    google.started()
    controls.started()
    privacy.started(fresh)
    size?.let(app::command)
    audio.started()
    microphone.started()
    bluetooth.started()
    if (playServices) signIns.started()
    read(others.first).http.started(record)
    configured.apply(state)
    if (!waits) return
    val named = this.activity
    if (named == null) shell.handle("launch", JsonObject(emptyMap()))
    else app.shell(listOf("am", "start", "-W", "-n", named))
  }

  private fun started(
    fresh: Boolean,
    activity: Boolean = true,
    more: List<String> = emptyList(),
  ): AgloseApp {
    val run = AgloseLog.Run()
    this.run = run
    val kept =
      clock.options() +
        (animatorScale?.let { listOf("--anim-scale", it) } ?: emptyList()) +
        (permissionPolicy?.let { listOf("--permissions", it) } ?: emptyList()) +
        (device.cutout?.let { listOf("--cutout", it) } ?: emptyList())
    val options = (if (activity) kept else kept + NO_ACTIVITY) + more
    val started =
      launch(fresh, options) {
        log.add(it, run)
        entries.add(it)
        privacy.logged(it)
      }
    if (car) started.command("car show")
    run.pid = started.pid
    val startedAt = System.nanoTime()
    started.exit.thenAccept { exit ->
      if (retired === started) return@thenAccept
      val ranMs = (System.nanoTime() - startedAt) / 1_000_000
      if (relaunch && exit.status == 0 && ranMs >= relaunchAfterMs) {
        thread(isDaemon = true, name = "aglose-relaunch") { startAgain(started, exit) }
        return@thenAccept
      }
      over(exit)
    }
    read(others.first).ui.started(started)
    if (started.installed != null) others.started()
    started.installed?.follow { if (retired !== started) others.follow(it) }
    errors.started()
    read(others.first).inspect.started()
    read(others.first).reader.started(started)
    findings.started(started)
    onStarted(started)
    return started
  }

  /** The app's own end, or that it could not start again. */
  private fun over(exit: AgloseApp.Exit) {
    media.finish(AgloseMedia.EXIT)
    entries.flush()
    AgloseFindings.stall(exit.reason)?.let {
      errors.stalled(it)
      findings.stalled(it)
    }
    emit(
      buildJsonObject {
        put("event", "exit")
        put("code", exit.status)
        put("reason", exit.reason)
      },
    )
    onAppExit(exit.status)
  }

  /** Starts the app again after [finished], unless a `restart` already has. */
  private fun startAgain(finished: AgloseApp, exit: AgloseApp.Exit) = turn.withLock {
    if (ended || launched !== finished) return@withLock
    err.println("aglose-bridge: the app finished; starting it again")
    runCatching { restart(keepData = true, reason = "finished") }
      .onFailure {
        over(AgloseApp.Exit(exit.status, "it finished and could not start again: ${it.message}"))
      }
  }

  /**
   * Back on the app's first screen puts the app in the background, as on a device, and with no home
   * screen there is nothing to open it from: it comes back to the front.
   */
  private fun reopened(behind: AgloseApp) {
    thread(isDaemon = true, name = "aglose-reopen") {
      Thread.sleep(REOPEN_AFTER_MS)
      turn.withLock {
        if (ended || launched !== behind) return@withLock
        // The app may be ending instead, which [startAgain] is for.
        runCatching {
          if (app.info().activity == null) shell.handle("launch", JsonObject(emptyMap()))
        }
          .onFailure { err.println("aglose-bridge: ${it.message}") }
      }
    }
  }

  internal fun reply(request: JsonObject): JsonObject =
    // The log and the sound are this bridge's own: a viewer reads them whatever the app is doing.
    if (request.string("cmd") in OWN) answer(request) else turn.withLock { answer(request) }

  private fun answer(request: JsonObject): JsonObject {
    val result = runCatching {
      try {
        others.named(request)?.let(named::set)
        handle(request)
      } finally {
        named.remove()
      }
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
    refusal(cmd, request.keys)?.let { throw IllegalArgumentException(it) }
    others.check(cmd, request)
    return when (cmd) {
      in AgloseOtherApps.FIELDS -> others.foreground(request)
      "ping" -> buildJsonObject { put("pong", app.command("ping") == "pong") }
      "info" -> info()
      "screenshot" -> screenshot(request)
      "hierarchy" -> hierarchy()
      "find" ->
        found()
          .map { it to node(it) }
          .filter { (_, node) -> matches(node, ApksimBridge.selectorOf(request)) }
          .let { all ->
            buildJsonObject {
              put("count", all.size)
              put("nodes", JsonArray(withCovers(all)))
            }
          }
      "nodeAt" -> nodeAt(request)
      "tap" -> tap(request)
      "touch" -> touch.line(request)?.let(::act) ?: JsonObject(emptyMap())
      "scroll" -> scroll(request)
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
      "back" -> act("back").also { if (relaunch && !car && !launcher) reopened(launched) }
      "text" -> text(request)
      "rotate" -> rotate(request.string("value") ?: "right")
      "resize" -> resize(request)
      "wait" -> settle(request)
      "restart" -> restart(request.boolean("keepData") ?: (request.boolean("clearData") != true))
      "clearData" -> restart(keepData = false)
      "device" -> device.handle(cmd, request).also { size = null }
      "startActivity" -> startActivity(request)
      "startService" -> am(listOf("start-service"), request)
      "broadcast" -> am(listOf("broadcast"), request)
      "logcat" -> log.handle(request)
      "quit" -> buildJsonObject { put("quit", "ok") }
      "pick" ->
        if (hostEvents && request.int("answer") != null) host.pick(request)
        else shell.handle(cmd, request)
      "clipboard" -> {
        val text = request.string("text").takeIf { hostEvents }
        text?.let(host::copy)
        // What it holds now, as the answer to a new text is too.
        device.handle(cmd, if (text == null) request else JsonObject(request - "text"))
      }
      in AgloseShell.FIELDS -> shell.handle(cmd, request).also { if (cmd == "settings") keep(it) }
      in AgloseClock.FIELDS -> clock.handle(request)
      in AgloseWatch.FIELDS -> watch.handle(cmd, request)
      in AglosePhone.FIELDS -> home.handle(cmd, request)
      in AgloseFace.FIELDS -> face.handle(request)
      in AgloseHealth.FIELDS -> health.handle(request)
      in AgloseUi.FIELDS -> read(others.current(request)).ui.handle(cmd, request)
      in AgloseMedia.FIELDS -> media.handle(cmd, request)
      in AgloseAudio.FIELDS -> audio.handle(request)
      in AgloseMicrophone.FIELDS -> microphone.handle(request)
      in AgloseBluetooth.FIELDS -> bluetooth.handle(request)
      in AgloseLifecycle.FIELDS -> lifecycle.handle(cmd, request)
      in AgloseSurfaces.FIELDS -> surfaces.handle(cmd, request)
      in AgloseGoogle.FIELDS -> google.handle(cmd, request)
      in AgloseGenAi.FIELDS -> model.handle(request)
      in AgloseControls.FIELDS -> controls.handle(request).also { panelWatcher }
      in AgloseHttp.FIELDS -> read(others.current(request)).http.handle(request)
      in AgloseFiles.FIELDS -> files.handle(request)
      in AglosePrivacy.FIELDS -> privacy.handle(request)
      in AgloseErrors.FIELDS -> errors.also { entries.flush() }.handle(request)
      in AgloseFindings.FIELDS -> findings.handle(request).also { if (findings.watching()) watcher }
      in AgloseData.FIELDS -> data.handle(cmd, request)
      in AgloseInspect.FIELDS -> read(others.current(request)).inspect.handle(cmd, request)
      in AgloseState.FIELDS -> configured.handle(request)
      in AgloseScreenReader.FIELDS -> read(others.current(request)).reader.handle(request)
      in AgloseFocus.FIELDS -> read(others.current(request)).focus.handle(request)
      in AgloseLeaks.FIELDS -> read(others.current(request)).leaks.handle(request)
      STRICT_MODE -> strictMode(request)
      "snapshotData" -> snapshots.saveTo(request)
      "exportData" -> snapshots.export()
      in AgloseSnapshots.FIELDS -> snapshots.handle(request)
      in AgloseBackup.FIELDS -> backup.handle(cmd, request)
      "reload" -> replacing().reload(request) { keep, why -> restart(keep, reason = why) }
      "update" -> replacing().update(request) { keep, why -> restart(keep, reason = why) }
      else -> device.handle(cmd, request).also { if (cmd == "permissions") keepPolicy(request) }
    }
  }

  /** apksim lists what the framework's StrictMode finds in the app's own code. */
  private fun strictMode(request: JsonObject): JsonObject {
    val command =
      when (val op = request.string("op") ?: "list") {
        "list" -> "strictmode"
        "enable" -> "strictmode on"
        "clear" -> "strictmode clear"
        else -> throw IllegalArgumentException("strictMode op is list, clear or enable, not $op")
      }
    val answer = Json.parseToJsonElement(app.plugin(AgloseInspect.PLUGIN, command)).jsonObject
    if (request.string("op") == "clear") return buildJsonObject { put("cleared", true) }
    return JsonObject(mapOf("enabled" to answer.getValue("on")) + (answer - "on"))
  }

  private fun replacing() = checkNotNull(reload) { "this launch's APK cannot be replaced" }

  /** apksim does not keep this setting with the app's data: a device does, so it is given again. */
  private var animatorScale: String? = null

  private fun keep(setting: JsonObject) {
    if (setting.string("key") == ANIMATOR_SCALE && setting.string("namespace") == "global") {
      setting.string("value")?.let { animatorScale = it }
      if (setting.boolean("deleted") == true) animatorScale = null
    }
  }

  /** How permission requests are answered, when not as the launch said. */
  private var permissionPolicy: String? = null

  private fun keepPolicy(request: JsonObject) {
    if (request.boolean("reset") == true) permissionPolicy = "grant"
    request.string("policy")?.let { permissionPolicy = it }
  }

  private val clock = AgloseClock(time, timeZone) { app }
  private val home = AglosePhone { app }
  private val watch = AgloseWatch(home.takeIf { launcher && !kept }) { app }
  private val face = AgloseFace({ app })
  private val google = AgloseGoogle(playServices) { app }
  private val model = AgloseGenAi(playServices, ::emit) { app }
  private val device = AgloseDevice(watch) { app }
  private val shell = AgloseShell(watch) { app }
  private val health = AgloseHealth { app }
  private val media = AgloseMedia(event = ::emit) { app }
  private val audio =
    AgloseAudio(soundMode, soundIsNative) { launched }.apply { soundFile?.let(::record) }
  private val microphone = AgloseMicrophone(hasMicrophone, ::emit) { launched }
  private val bluetooth = AgloseBluetooth(::emit) { app }
  private val files = AgloseFiles { app }
  private val host = AgloseHost(files, ::emit) { app }

  /** Whether [line], which apksim printed, was an event of a plugin's. */
  fun heard(line: String): Boolean = (hostEvents && host.heard(line)) || model.heard(line)

  private val privacy =
    AglosePrivacy(canaries, ownPlace, ::emit, { read(others.first).http }, files, { apk }) {
      launched
    }
  private val data = AgloseData(files::names) { app }
  private val snapshots = AgloseSnapshots { app }
  private val backup =
    AgloseBackup(restart = { restart(keepData = false, reason = "restore", from = it) }) { app }
  private val surfaces = AgloseSurfaces { app }
  private val lifecycle =
    AgloseLifecycle(stopProcess = { restart(keepData = true, activity = false) }) { app }
  private val screen = AgloseScreen()
  private val controls = AgloseControls(panels, playServices, ::handle, ::emit) { app }
  private val touch = AgloseTouch()
  private val configured = AgloseState(::handle)

  private fun info(): JsonObject {
    val info = app.info()
    return buildJsonObject {
      put("backend", "aglose")
      put("package", info.packageName)
      val surface = watch.surface()
      // One behind the home or lock screen is stopped: nothing of the app is in front.
      if (surface != null || !behind()) info.activity?.let { put("activity", it) }
      surface?.let { put("surface", it) }
      put("sdk", info.apiLevel)
      put("width", info.width)
      put("height", info.height)
      put(
        "display",
        buildJsonObject {
          put("width", info.width)
          put("height", info.height)
          put("densityDpi", (info.density * DP_DPI).toInt())
          put("widthDp", (info.width / info.density).roundToInt())
          put("heightDp", (info.height / info.density).roundToInt())
          put("rotation", info.rotation)
          put("round", info.round)
        },
      )
      // None while the app starts, or for another process's screen.
      runCatching { fingerprint() }
        .getOrNull()
        ?.ifEmpty { null }
        ?.let { put("screenFingerprint", it) }
      others.describe(info.packageName).forEach { (key, value) -> put(key, value) }
    }
  }

  private fun behind(): Boolean =
    Regex(" behind=(\\S+)").find(app.command("info"))?.let { it.groupValues[1] != "none" } ?: false

  private fun scroll(request: JsonObject): JsonObject {
    // The control channel's positive vscroll is a wheel turned up, as apksim's amount is.
    val up = request.number("vscroll") ?: 0.0
    // A trackpad's scroll is a little sideways too, which is no reason to refuse the rest of it.
    require(up != 0.0 || (request.number("hscroll") ?: 0.0) == 0.0) {
      "scroll: the aglose backend scrolls up and down only; use swipe"
    }
    val done = act("wheel ${request.whole("x")} ${request.whole("y")} $up")
    request.int("settleMs")?.let { Thread.sleep(it.toLong().coerceIn(0, WAIT_MAX_MS.toLong())) }
    return done
  }

  private fun screenshot(request: JsonObject): JsonObject {
    val display = request.int("display") ?: 0
    val path = request.string("path")
    if (path == null) {
      // Another app than the device's own is not on the device's live frames.
      val live = launched.takeIf { display == 0 && app === it }
      return screen.answer(request, others.packageOf(request), display, live) { png(display) }
    }
    val png = png(display)
    val (width, height) = ApksimBridge.pngSize(png)
    File(path).writeBytes(png)
    return buildJsonObject {
      put("width", width)
      put("height", height)
      put("path", File(path).absolutePath)
    }
  }

  private fun png(display: Int): ByteArray = surfaces.screenshot(display) ?: app.screenshot()

  /**
   * Every accessibility node on the display, in the control channel's shape. `ui find` needs a
   * condition and stops at 20 nodes unless told otherwise; all of ours have `enabled`, either way.
   * Its `offscreen` also marks a row behind an app's bottom bar, which the simulator's hierarchy
   * keeps, so what is off the display is told by the bounds, the first node being a whole window.
   */
  private fun nodes(): List<JsonObject> = found().map(::node)

  /** [nodes] as apksim says them. */
  private fun found(): List<JsonObject> {
    val found =
      listOf(true, false).flatMap { enabled ->
        val answer = app.command("ui find enabled=$enabled limit=$MAX_NODES")
        Json.parseToJsonElement(answer).jsonObject.getValue("nodes").jsonArray.map { it.jsonObject }
      }
    val screen = found.firstOrNull()?.let(::bounds) ?: return emptyList()
    return found.filter { it.boolean("offscreen") != true || bounds(it).intersects(screen) }
  }

  /** The deepest node [nodes] lists of those drawn at a pixel; `ui at` counts bare layouts too. */
  private fun nodeAt(request: JsonObject): JsonObject {
    val at = app.command("ui at ${request.whole("x")} ${request.whole("y")}")
    val path = Json.parseToJsonElement(at).jsonObject["path"]?.jsonArray.orEmpty()
    val listed = found().associateBy { it["id"] }
    val node = path.asReversed().firstNotNullOfOrNull(listed::get)
    return buildJsonObject { put("node", node?.let(::node) ?: JsonNull) }
  }

  private fun byId(): Map<String, JsonObject> =
    found().associate { it.string("id").orEmpty() to node(it) }

  private fun tree(): JsonObject = Json.parseToJsonElement(app.command("ui tree")).jsonObject

  /**
   * [all], each of them that something else would be tapped in place of with `coveredBy`: what a
   * touch at its centre reaches first, when that takes touches and is neither it, in it nor around
   * it. Two nodes of one Compose screen are its own business, as in the simulator.
   */
  private fun withCovers(all: List<Pair<JsonObject, JsonObject>>): List<JsonObject> {
    if (all.isEmpty() || all.size > COVERS) return all.map { it.second }
    val listed = found().associateBy { it.string("id") }
    return all.map { (raw, node) ->
      val id = raw.string("id") ?: return@map node
      val at = bounds(raw)
      val hit =
        Json.parseToJsonElement(app.command("ui at ${at.centerX.toInt()} ${at.centerY.toInt()}"))
      val front = hit as? JsonObject ?: return@map node
      val paths =
        (listOf(front) + (front["others"] as? JsonArray).orEmpty().map { it.jsonObject }).map {
          (it["path"] as? JsonArray).orEmpty().map { part -> part.jsonPrimitive.content }
        }
      val cover = paths.firstNotNullOfOrNull { path ->
        path.lastOrNull { listed[it]?.boolean("clickable") == true }?.let { it to path }
      }
      when {
        cover == null || id in cover.second -> node
        // Around it: a path to it goes through what takes the touch.
        paths.any { id in it && cover.first in it } -> node
        id.startsWith("c") && cover.first.startsWith("c") -> node
        else -> JsonObject(node + ("coveredBy" to node(listed.getValue(cover.first)!!)))
      }
    }
  }

  /**
   * What the screen is made of and not what it says, as the simulator's `info` has it. The two are
   * not equal for one screen: apksim lists its nodes in its own way.
   */
  private fun fingerprint(): String = ScenarioPhoneSteps.screenFingerprint(hierarchy())

  /** The flat list, which a recording takes its fingerprints from. */
  private fun hierarchy(): JsonObject = buildJsonObject { put("nodes", JsonArray(nodes())) }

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
    val actions = (from["actions"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
    val flags =
      listOfNotNull(
        CLICKABLE.takeIf { from.boolean("clickable") == true },
        JsonPrimitive("longClickable").takeIf { "long-click" in actions },
        JsonPrimitive("scrollable").takeIf { "scroll" in actions },
        JsonPrimitive("editable").takeIf { from.boolean("field") == true },
      )
    if (flags.isNotEmpty()) put("flags", JsonArray(flags))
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
          "clickable" ->
            (CLICKABLE in (node["flags"] as? JsonArray).orEmpty()) == value.booleanOrNull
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
      if (line.isNotEmpty()) act(typed(line))
    }
    return buildJsonObject { put("typed", text.length) }
  }

  /** apksim splits a command at its spaces, so text with some to keep goes as Base64. */
  private fun typed(line: String): String =
    if (line == line.split(SPACES).joinToString(" ").trim()) "type $line"
    else "type64 ${Base64.getEncoder().encodeToString(line.toByteArray())}"

  /** The last `resize`, which a restarted app starts without: the window's size, with one. */
  private var size: String? = null

  /**
   * Left, right, portrait and landscape are apksim's own; a rotation in degrees is reached by
   * quarter turns.
   */
  private fun rotate(value: String): JsonObject {
    val degrees = value.toIntOrNull() ?: return act("rotate $value")
    require(degrees in 0..270 && degrees % 90 == 0) { "rotate: 0, 90, 180 or 270, not $value" }
    val turns = (degrees / 90 - app.info().rotation / 90).mod(4)
    if (turns == 0) return buildJsonObject { put("answer", "unchanged") }
    return (1..turns).map { act("rotate right") }.last()
  }

  private fun resize(request: JsonObject): JsonObject {
    val density =
      request.string("density")?.let { name ->
        DENSITIES[name]
          ?: name.removeSuffix("dpi").toDoubleOrNull()
          ?: throw IllegalArgumentException("resize: unknown density $name")
      }
    if (kept) {
      // apksim's `device WxH` would make a phone or a tablet of it.
      val now = (app.info().density * DP_DPI).roundToInt()
      require(density == null || density.roundToInt() == now) {
        "resize: the aglose backend keeps a watch's and a television's density, $now dpi"
      }
      val line = "size ${request.whole("widthDp")}x${request.whole("heightDp")}"
      return act(line).also { size = line }
    }
    val suffix = if (density == null) "" else "@${density / DP_DPI}"
    val line = "device ${request.whole("widthDp")}x${request.whole("heightDp")}$suffix"
    return act(line).also { size = line }
  }

  private fun settle(request: JsonObject): JsonObject {
    val until = request.string("until")
    require(until == null || until == "still") { "wait takes `until: still`, not $until" }
    val start = System.nanoTime()
    if (until == null) {
      // The app runs by itself here, so this only lets it.
      val ms = request.int("ms") ?: request.int("settleMs") ?: 0
      require(ms in 0..WAIT_MAX_MS) { "wait takes 0 to $WAIT_MAX_MS ms" }
      Thread.sleep(ms.toLong())
      return buildJsonObject { put("waitedMs", (System.nanoTime() - start) / 1_000_000) }
    }
    val maxMs = request.int("ms") ?: request.int("settleMs") ?: STILL_TIMEOUT_MS
    val why =
      try {
        app.command("settle $maxMs ${request.int("quietMs") ?: STILL_QUIET_MS}")
        null
      } catch (e: AgloseCommandFailed) {
        e.message
      }
    return buildJsonObject {
      put("still", why == null)
      if (why != null) put("why", why)
      put("waitedMs", (System.nanoTime() - start) / 1_000_000)
    }
  }

  /** The app's process again; its data is kept unless `keepData` is false. */
  private fun restart(
    keepData: Boolean,
    activity: Boolean = true,
    reason: String = "restart",
    from: File? = null,
  ): JsonObject {
    val start = System.nanoTime()
    close()
    named.remove() // it was an app of the device that has ended
    opened(
      fresh = !keepData,
      activity,
      from?.let { listOf(AgloseSnapshots.FROM, it.path) }.orEmpty(),
    )
    return buildJsonObject {
      put("reason", reason)
      put("keptData", keepData)
      put("totalMs", (System.nanoTime() - start) / 1_000_000)
      put("info", info())
    }
  }

  private fun act(line: String): JsonObject = buildJsonObject { put("answer", app.command(line)) }

  private fun startActivity(request: JsonObject): JsonObject {
    val state = request.string("savedState")?.takeIf { it.isNotEmpty() }
    // A session that has just started again has nothing yet that a new process would clear away.
    val only = (request["intent"] as? JsonObject)?.takeIf { it.keys == setOf("component") }
    val component = only?.string("component")?.substringAfter('/')
    if (state != null && component != null && lifecycle.isAlone(component)) {
      lifecycle.restore(state)
      return buildJsonObject { put("restored", component) }
    }
    // The app's process ends, as with `am start -S`, and comes back for this activity alone.
    if (request.boolean("forceStop") == true) restart(keepData = true, activity = false)
    return am(listOf("start", "-W"), request).also { state?.let(lifecycle::restore) }
  }

  private fun am(op: List<String>, request: JsonObject): JsonObject {
    val args = ApksimBridge.intentArgs(request) { app.info().packageName }
    return buildJsonObject { put("am", app.shell(listOf("am") + op + args)) }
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
    private val OWN = setOf("logcat", "audio", "microphone")
    private val SPACES = Regex("\\s+")
    private const val MAX_NODES = 10_000

    /** More than this many matches are a list, not something to tap. */
    private const val COVERS = 20
    private const val LONG_PRESS_MS = 600
    private const val SWIPE_MS = 300
    private const val STILL_TIMEOUT_MS = 3_000
    private const val WAIT_MAX_MS = 600_000
    private const val STILL_QUIET_MS = 400
    const val REOPEN_AFTER_MS = 500L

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
        "screenshot" to setOf("path", "display") + AgloseScreen.FIELDS,
        // `flat` or not: it is a list either way.
        "hierarchy" to setOf("flat"),
        "find" to POINT - setOf("x", "y", "index"),
        "nodeAt" to setOf("x", "y"),
        "tap" to POINT,
        "longPress" to POINT + "durationMs",
        "touch" to AgloseTouch.FIELDS,
        "scroll" to setOf("x", "y", "vscroll", "hscroll", "settleMs"),
        "swipe" to setOf("x1", "y1", "x2", "y2", "durationMs"),
        "key" to setOf("key", "meta"),
        "back" to emptySet(),
        "text" to setOf("text", "replace"),
        "rotate" to setOf("value"),
        "resize" to setOf("widthDp", "heightDp", "density"),
        "wait" to setOf("until", "ms", "settleMs", "quietMs"),
        "restart" to setOf("keepData", "clearData"),
        "clearData" to emptySet(),
        "startActivity" to ApksimBridge.INTENT_FIELDS + setOf("forceStop", "savedState"),
        "startService" to ApksimBridge.INTENT_FIELDS,
        "broadcast" to ApksimBridge.INTENT_FIELDS,
        "logcat" to AgloseLog.FIELDS,
        "quit" to emptySet(),
      ) +
        AgloseShell.FIELDS +
        AgloseClock.FIELDS +
        AgloseDevice.FIELDS +
        AgloseWatch.FIELDS +
        AglosePhone.FIELDS +
        AgloseFace.FIELDS +
        AgloseHealth.FIELDS +
        AgloseUi.FIELDS +
        AgloseLifecycle.FIELDS +
        AgloseMedia.FIELDS +
        AgloseAudio.FIELDS +
        AgloseMicrophone.FIELDS +
        AgloseBluetooth.FIELDS +
        AgloseSurfaces.FIELDS +
        AgloseGoogle.FIELDS +
        AgloseGenAi.FIELDS +
        AgloseControls.FIELDS +
        AgloseHttp.FIELDS +
        AgloseFiles.FIELDS +
        AglosePrivacy.FIELDS +
        AgloseData.FIELDS +
        AgloseErrors.FIELDS +
        AgloseFindings.FIELDS +
        AgloseInspect.FIELDS +
        AgloseLeaks.FIELDS +
        AgloseState.FIELDS +
        AgloseScreenReader.FIELDS +
        AgloseFocus.FIELDS +
        mapOf(STRICT_MODE to setOf("op")) +
        AgloseSnapshots.FIELDS +
        AgloseBackup.FIELDS +
        AgloseReload.FIELDS +
        AgloseOtherApps.FIELDS

    fun takes(command: String): Boolean = command in FIELDS

    /** Why [command] with these [fields] is not answered, or null when it is. */
    fun refusal(command: String, fields: Set<String>): String? {
      val lacks = missing(command, fields) ?: return null
      return "$command: the app runs on apksim, which has no $lacks. Launch with " +
        "--backend robolectric for all of android-simulator's commands; `ready` lists apksim's"
    }

    /** What apksim lacks of [command] with these [fields], as a person would name it. */
    fun missing(command: String, fields: Set<String>): String? {
      val allowed = FIELDS[command] ?: return "`$command` command"
      val unsupported = fields - setOf("cmd", "id", "device") - allowed
      if (unsupported.isEmpty()) return null
      return unsupported.sorted().joinToString { "`$it`" } + " in `$command`"
    }

    /** `watch` or `tv`: what a `--device` that is only a size is. */
    const val KIND = "--device-kind"
    private val SURFACES = setOf("auto", "xr", "glasses")
    private val NO_CAMERA = setOf("wear", "watch", "tv")
    const val NO_ACTIVITY = "--no-activity"
    private const val ANIMATOR_SCALE = "animator_duration_scale"
    const val CLOCK = "--clock"
    const val TIME_ZONE = "--timezone"
    private const val STRICT_MODE = "strictMode"
    const val STRICT = "--strict-mode"
    const val PROCESSES = "--processes"
    const val BUILD = "--build"

    /** A system property as apksim starts with it, and the `Build` field Android reads from it. */
    const val PROP = "--prop"

    /** Options that apksim has under the same names. */
    private val PASSED =
      listOf("--device", "--fold", "--locale", "--appearance", "--font-scale") +
        listOf("--activity", "--wifi", "--cellular", "--location", "--anr-timeout", "--debug") +
        // A `display` command's comes after it, and has the last word.
        listOf("--cutout", KIND)
    const val INSPECT = "--inspect-network"
    const val NO_INSPECT = "--no-inspect-network"
    const val REPLAY = "--network-replay"
    const val GLASSES = "--glasses"

    /** Tiles and widgets by the simulator's own renderers: our `wear-renderers` plugin. */
    const val WEAR_RENDERERS = "--wear-renderers"

    /** `--dwf-runtime builtin`: a Watch Face Format face by our `wff-runtime` plugin. */
    const val FACE_PLAYER = "--face-player"
    const val CAR = "--car"
    const val RELAUNCH = "--relaunch"
    const val SCREEN_READER = "--screen-reader"
    private const val PLUGIN = "--plugin"
    const val PLUGIN_OPTION = "--plugin-opt"
    const val PLUGINS = "lib-apksim-plugins"

    /**
     * `listen:PATH` or `connect:PATH`: a Unix socket on which this app shares the Wearable Data
     * Layer with one on another device, a phone listening and a watch connecting.
     */
    const val PEER = "--peer"

    /** Another app on the same device. */
    const val BESIDE = "--beside"
    const val LAUNCHER_ENV = "ANDROID_SIMULATOR_AGLOSE_APKSIM"

    /** What of the bridge's own arguments apksim takes as they are. */
    internal fun passed(args: List<String>): List<String> = PASSED.flatMap { flag ->
      val value = args.indexOf(flag).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
      if (value == null) emptyList() else listOf(flag, value)
    }

    /** [args] with the clock of their `--state` files, unless they name one: `--backend` does. */
    internal fun withStateClock(args: List<String>): List<String> {
      if (CLOCK in args || TIME_ZONE in args) return args
      return try {
        val device = args.flagValuesAll(AgloseState.DEVICE).lastOrNull() ?: "phone"
        val files = args.flagValuesAll(AgloseState.FLAG).map(::File)
        args +
          AgloseState.clock(AgloseState.read(files, device))
            .first
            ?.let(AgloseState::options)
            .orEmpty()
      } catch (e: IllegalArgumentException) {
        fail(e.message ?: "$e")
      }
    }

    fun main(args: List<String>) {
      if (args.isEmpty() || "--help" in args || "-h" in args) return println(USAGE)
      // Ahead of the first launch, for an image or a machine that has no network later.
      if (args.first() == "--install") {
        val launcher = runCatching { AgloseInstall().launcher() }
        return println(launcher.getOrElse { fail(it.message ?: "$it") })
      }
      val apk = AgloseReload.file(args.first())
      if (!apk.isFile) fail("no such APK: $apk")
      val apps = AgloseClientApps()
      val rest = withStateClock(args.drop(1))
      fun value(flag: String) =
        rest.indexOf(flag).takeIf { it >= 0 }?.let { rest.getOrNull(it + 1) }
      val beside = rest.flagValuesAll(BESIDE).map(AgloseReload::file)
      beside.firstOrNull { !it.isFile }?.let { fail("no such APK: $it") }
      val packages = if (beside.isEmpty()) emptyList() else (listOf(apk) + beside).map(::packageOf)
      val launcher =
        (value("--apksim") ?: System.getenv(LAUNCHER_ENV))?.ifBlank { null }?.let(::File)
          ?: runCatching { AgloseInstall().launcher() }.getOrElse { fail(it.message ?: "$it") }
      if (!launcher.canExecute()) fail("not an executable: $launcher")
      val playServices = AgloseGoogle.available(launcher)
      val marked = AglosePrivacy.FLAG in rest
      val slots = if (marked) AglosePrivacy.DATA_SLOTS else "androidsimulator"
      fun rules(flag: String) =
        rest
          .flagValuesAll(flag)
          .joinToString(",")
          .ifEmpty { null }
          ?.also {
            runCatching { Findings.select(it) }.onFailure { e -> fail("$flag: ${e.message}") }
          }
      val state =
        listOf(
            AgloseState.Entry("screenReader", JsonObject(mapOf("enabled" to JsonPrimitive(true)))),
          )
          .filter { SCREEN_READER in rest } +
          runCatching {
            val files = rest.flagValuesAll(AgloseState.FLAG).map(::File)
            AgloseState.clock(AgloseState.read(files, value(AgloseState.DEVICE) ?: "phone")).second
          }
            .getOrElse { fail(it.message ?: "$it") }
      // As the simulator: only an app that a person looks at is heard.
      val sound =
        value(AgloseAudio.FLAG) ?: if ("--window" in rest) AgloseAudio.HOST else AgloseAudio.MUTE
      if (sound !in AgloseAudio.MODES && sound != AgloseAudio.SHELL) {
        fail("${AgloseAudio.FLAG} is ${AgloseAudio.MODES.joinToString()}, not $sound")
      }
      val soundIsNative = System.getProperty("os.name").startsWith("Mac")
      val watchOrTv = KIND in rest || value("--device") in NO_CAMERA
      // Silence until `microphone` gives it a sound. A television has none.
      val microphone =
        value(KIND) != "tv" && value("--device") != "tv" && AgloseMicrophone.takes(launcher)
      val peer = value(PEER)
      if (peer != null && !(playServices && takes(launcher, AgloseGoogle.WEARABLE))) {
        fail("$PEER: this apksim build has no Wearable Data Layer")
      }
      // Data slots of its own, so `--fresh` never clears what the person's own apksim runs keep.
      val options =
        listOf("--headless", "--no-autofill", "--data-slots", slots) +
          // The simulator's own screen has no system bars, so neither has this one.
          listOf("--status-bar", "off", "--nav-bar", "off") +
          // The simulator's default too: a request is granted, not left waiting.
          listOf("--permissions", value("--permissions") ?: "grant") +
          // Else `android.opengl` draws nothing in an app without native code. Without the host's
          // library it draws nothing either way.
          listOf("--gles", "on") +
          AgloseGles.options() +
          passed(rest) +
          rest.flagValuesAll(BUILD).flatMap { listOf(BUILD, it) } +
          rest.flagValuesAll(PROP).flatMap { listOf(PROP, it) } +
          // A face is what is in front, and a face's or a car's app may have no activity to start.
          listOf(NO_ACTIVITY).filter { it in rest || "--watchface" in rest || CAR in rest } +
          listOf("--launcher", GLASSES).filter { it in rest } +
          listOf(AgloseGoogle.WEARABLE).filter { playServices && takes(launcher, it) } +
          (if (playServices)
            listOf(PLUGIN, plugin(AgloseGoogle.PLUGIN).path) + AgloseGenAi.options(state)
          else emptyList()) +
          (if (playServices && ApkFormFactor.inspect(apk).hasFirebaseAuth)
            listOf(PLUGIN, plugin(AgloseFirebase.PLUGIN).path) + AgloseFirebase.options(rest)
          else emptyList()) +
          (if (AgloseData.available(launcher)) listOf(PLUGIN, plugin("app-data").path)
          else emptyList()) +
          (if (ApkFormFactor.inspect(apk).hasAppFunctions)
            listOf(PLUGIN, plugin("app-functions").path)
          else emptyList()) +
          // `theme`, `leaks` and `strictMode`. A plugin makes a start cold, as the Play services
          // do.
          (if (playServices || marked || STRICT in rest || AgloseLeaks.DETECT in rest)
            listOf(PLUGIN, plugin(AgloseInspect.PLUGIN).path)
          else emptyList()) +
          (value(AgloseHost.FLAG)?.let {
            listOf(PLUGIN, plugin(AgloseHost.PLUGIN).path, "--jvm", "-D${AgloseHost.DIR}=$it")
          } ?: emptyList()) +
          (if (WEAR_RENDERERS in rest) listOf(PLUGIN, plugin("wear-renderers").path)
          else emptyList()) +
          (if (FACE_PLAYER in rest) facePlayer(File(value("--watchface") ?: apk.path))
          else emptyList()) +
          (if (ApkFormFactor.inspect(apk).isWatchFacePushClient && AgloseFacePush.takes(launcher))
            facePush(player = FACE_PLAYER in rest)
          else emptyList()) +
          (if (STRICT in rest) listOf("--jvm", "-D${AgloseInspect.STRICT}=true") else emptyList()) +
          (if (marked)
            listOf(PLUGIN, plugin(AglosePrivacy.PLUGIN).path) +
              AglosePrivacy.options(place = "--location" in rest)
          else emptyList()) +
          // As the simulator: a component that names a process runs in it, started on first use.
          // A build from before the option runs them all in one, whatever is asked.
          (if (takes(launcher, PROCESSES)) listOf(PROCESSES, value(PROCESSES) ?: "declared")
          else emptyList()) +
          (peer?.let { listOf("--jvm", "-Dapksim.experimental.wearablePeer=$it") } ?: emptyList()) +
          JailProxy.properties(JailProxy.start()).flatMap { listOf("--jvm", it) } +
          AgloseAudio.options(sound, soundIsNative) +
          (if (microphone) listOf(AgloseMicrophone.FLAG, AgloseMicrophone.LIVE) else emptyList()) +
          (if (NO_INSPECT in rest) emptyList() else AgloseHttp.OPTIONS) +
          (value(REPLAY)?.let { listOf("--network", "replay", File(it).absolutePath) }
            ?: emptyList()) +
          // A phone has cameras in the simulator too. A watch and a television have none.
          (if (watchOrTv) emptyList() else listOf("--camera", "fake"))
      value("--debug")?.let { System.err.println("aglose-bridge: JDWP on 127.0.0.1:$it") }
      // As the simulator: with no display the app runs without its window.
      val window = "--window" in rest && !GraphicsEnvironment.isHeadless()
      if ("--window" in rest && !window)
        System.err.println("aglose-bridge: no display; running headless")
      val frames =
        value("--frames")?.let(::File)
          ?: if (window) Files.createTempFile("aglose-frames-", "").toFile() else null
      if (window) frames?.deleteOnExit()
      // The protocol's alone: a library that prints (Skia's, with --window) must not break it.
      val protocol = System.out
      System.setOut(System.err)
      var pump: FramePump? = null
      val work =
        if (AgloseReload.PROJECT in rest) Files.createTempDirectory("aglose-reload-").toFile()
        else null
      work?.let { Runtime.getRuntime().addShutdownHook(Thread { it.deleteRecursively() }) }
      val project = runCatching {
        work?.let { AgloseReload.build(rest, it, System.err::println) }
      }
        .getOrElse { fail(it.message ?: "$it") }
      val reload = AgloseReload(apk, project?.let { it::assemble }, work)
      lateinit var bridge: AgloseBridge
      val output = { line: String -> if (!bridge.heard(line)) System.err.println(line) }
      bridge =
        AgloseBridge(
          launch = { fresh, more, log ->
            // One left by an app that was killed: apksim binds no socket that is there.
            peer?.removePrefix("listen:")?.takeIf { it != peer }?.let { File(it).delete() }
            val flags = if (fresh) options + more + "--fresh" else options + more
            apps.start(launcher, reload.apk, flags, output, log, beside)
          },
          onStarted = { app ->
            // Here rather than by apksim's own option, which only logs that it failed.
            value("--watchface")?.let { AgloseFace({ app }).show(it) }
            pump?.close()
            pump = frames?.let { FramePump(app, it, System.err::println) }
          },
          out = protocol,
          inspectNetwork = INSPECT in rest || marked,
          time = value(CLOCK),
          timeZone = value(TIME_ZONE),
          car = CAR in rest,
          onAppExit = { if ("--keep-alive" !in rest) exitProcess(it) },
          playServices = playServices,
          packages = packages,
          reload = reload,
          kept = watchOrTv,
          rules = rules(AgloseFindings.ENABLE),
          rulesOff = rules(AgloseFindings.IGNORE),
          detectLeaks = AgloseLeaks.DETECT in rest,
          relaunch = RELAUNCH in rest,
          launcher = "--launcher" in rest,
          canaries = marked,
          ownPlace = marked && "--location" in rest,
          apk = apk,
          state = if (playServices) state.filterNot(AgloseGenAi::isModel) else state,
          activity = value("--activity"),
          holds = CAR !in rest && "--watchface" !in rest && "--launcher" !in rest,
          hostEvents = AgloseHost.FLAG in rest,
          panels =
            AgloseControls.Device(
              watch = value(KIND) == "watch" || value("--device") in setOf("wear", "watch"),
              tv = value(KIND) == "tv" || value("--device") == "tv",
              car = CAR in rest || value("--device") == "auto",
            ),
          soundMode = sound,
          soundIsNative = soundIsNative,
          hasMicrophone = microphone,
          soundFile = value(AgloseAudio.RECORD)?.let(::File),
        )
      try {
        bridge.start(fresh = "--fresh" in rest, from = value(AgloseSnapshots.FROM))
      } catch (e: Exception) {
        fail("the app did not start: ${e.message}")
      }
      if (window)
        AgloseWindow(
            bridge,
            frames!!,
            apk.nameWithoutExtension,
            resizes = !watchOrTv && value("--device") !in SURFACES,
          )
          .show()
      if (AgloseReload.LIVE in rest) {
        checkNotNull(project) { "--live needs --project <dir>" }
          .watch { changed ->
            System.err.println(
              "aglose-bridge: ${changed.size} source change(s) (${changed.first().fileName}…); reloading",
            )
            bridge.edited()
          }
      }
      // With no control channel the app runs until its window is closed or it ends.
      if ("--no-control" in rest) CountDownLatch(1).await()
      exitProcess(bridge.run(System.`in`.bufferedReader()))
    }

    /** Whether the apksim that [launcher] starts knows a launch [option]: its script reads them. */
    fun takes(launcher: File, option: String): Boolean = runCatching {
      "$option)" in launcher.readText()
    }
      .getOrDefault(false)

    /** Our plugin [id] for apksim: `simulator/apksim-plugins/<id>`, in the distribution. */
    private fun plugin(id: String): File =
      SimulatorRuntimeSupport.locateSidecarJars(PLUGINS).firstOrNull { it.name == "$id.jar" }
        ?: fail("no apksim plugin $id: this install has no $PLUGINS/$id.jar")

    /** The options that show [face] with the simulator's own player, which takes it compiled. */
    private fun facePlayer(face: File): List<String> {
      val plugin = plugin("wff-runtime")
      if (SimulatorRuntimeSupport.locateSidecarJars("lib-rcjvm").isEmpty()) {
        fail(
          "--dwf-runtime builtin needs the Watch Face Format compiler, lib-rcjvm of compose-preview",
        )
      }
      val environment = SimulatorHostEnvironment.discover()
      val compiled =
        ApkDwfExtractor.extractAndCompile(
          apk = face,
          javaBinary = File(System.getProperty("java.home"), "bin/java"),
          robolectricJars =
            SimulatorRuntimeSupport.locateRobolectricJars(environment.ensureAndroidSidecar),
          cacheRoot = composeAiCacheDir("simulator"),
          prepareSkikoNative = environment.prepareSkikoNative,
        ) ?: fail("no face in the Watch Face Format to compile in $face")
      return listOf(PLUGIN, plugin.path, "--jvm", "-Dcomposeai.simulator.dwfDir=$compiled")
    }

    /**
     * Watch Face Push for an app that installs faces, and the simulator's own player for them where
     * there is a compiler; [player] says that the launch has that plugin already.
     */
    private fun facePush(player: Boolean): List<String> {
      val push = listOf(PLUGIN, plugin(AgloseFacePush.PLUGIN).path)
      val library =
        SimulatorRuntimeSupport.locateSidecarJars("lib-rcjvm").firstOrNull()?.parentFile
          ?: return push
      val environment = SimulatorHostEnvironment.discover()
      return push +
        (if (player) emptyList() else listOf(PLUGIN, plugin("wff-runtime").path)) +
        AgloseFacePush.compiler(
          library,
          SimulatorRuntimeSupport.locateRobolectricJars(environment.ensureAndroidSidecar),
          composeAiCacheDir("simulator"),
        )
    }

    /** Whether [launcher]'s apksim has `--launcher` on a phone: before, only a watch had it. */
    fun hasHomeScreen(launcher: File): Boolean = runCatching {
      "-Dapksim.home=true" in launcher.readText()
    }
      .getOrDefault(false)

    /** Whether [launcher]'s apksim puts several apps on a device with no window. */
    fun takesSeveral(launcher: File): Boolean = runCatching {
      "HeadlessShell" in launcher.readText()
    }
      .getOrDefault(false)

    private fun packageOf(apk: File): String =
      ApkFormFactor.packageOf(apk) ?: fail("$apk is not a readable APK")

    private fun fail(message: String): Nothing {
      System.err.println("aglose-bridge: $message")
      exitProcess(ApksimBridge.EXIT_NOT_STARTED)
    }

    private const val USAGE =
      """usage: android-simulator aglose-bridge <app.apk> [--apksim <launcher>] [--device NAME|WxH@D]
                                       [--device-kind watch|tv]
                                       [--locale xx-YY] [--appearance dark|light]
                                       [--font-scale N] [--fresh] [--data-from DIR] [--launcher]
                                       [--watchface FACE [--face-player]] [--wear-renderers]
                                       [--activity PKG/CLASS]
                                       [--glasses] [--car] [--beside OTHER.apk]...
                                       [--permissions grant|deny|ask]
                                       [--processes declared|one]
                                       [--clock ISO[,frozen]] [--timezone ZONE]
                                       [--wifi on|off] [--cellular on|off]
                                       [--inspect-network | --no-inspect-network]
                                       [--network-replay FILE.har]
                                       [--project DIR [--module M] [--variant V]
                                        [--gradle-arg ARG]... [--live]]
                                       [--findings RULES [--findings-ignore RULES]]
                                       [--strict-mode] [--detect-leaks] [--screen-reader]
                                       [--state FILE]... [--state-device NAME]
                                       [--audio host|mute|none] [--audio-record FILE.wav]
                                       [--frames FILE] [--window] [--host-events DIR]
                                       [--keep-alive | --relaunch] [--no-control]
       android-simulator aglose-bridge --install

Experimental: run the APK in aglose's apksim (https://github.com/aglose/apksim, not the Android
CLI's `android apksim`) through its JVM client, and speak the simulator's JSON-lines control
protocol on stdio. `android-simulator <app.apk> --backend aglose` runs this with a launch's
ordinary options.

--install            download the apksim build this version uses, print its launcher, and exit;
                     otherwise the first launch downloads it (350 to 430 MB; Linux and Apple silicon Macs)
--apksim <launcher>  another apksim's launcher script; or ANDROID_SIMULATOR_AGLOSE_APKSIM
--device NAME        apksim's device: phone (default), tablet, foldable, wear, 411x891@2, ...
--device-kind KIND   watch or tv: what a --device that is only a size is, besides a phone or a tablet
--fold POSTURE       a folding device's at the start: open (default), half or closed
--locale, --appearance, --font-scale, --location LAT,LNG, --anr-timeout SECONDS, --debug PORT,
--build FIELD=VALUE (repeatable)       as apksim's own
--fresh              wipe the app's data first
--data-from DIR      start on a copy of the data in DIR, a snapshot that the `snapshot` command saved
--launcher           the device's own screens around the app: a home screen with its icons, shortcuts
                     and widgets; on a watch a watch face, the list of apps, notifications and tiles
--watchface FACE     start on this watch face instead of an activity: a class of the app's, or an
                     APK in the Watch Face Format with Google's runtime as the app
--face-player        draw that APK with the simulator's own player instead, with the face as the app
--wear-renderers     draw the app's tiles and Wear widgets with the simulator's own renderers
--activity PKG/CLASS start this activity instead of the launcher one
--glasses            AI glasses connected to the phone, for an app that shows a screen on them
--car                show the app's Car App Library service, as a car does (with --device auto)
--beside OTHER.apk   another app on the same device, repeatable: started when it is opened (the
                     `foreground` command) or an app needs it, with the same options
--permissions POLICY how the app's permission requests are answered: grant (default), deny, or
                     ask, which waits for the `permissions` command's `answer`
--processes WHICH    declared (default) gives each `android:process` of the app a process of its own
                     when something first calls into it; one runs them all in the app's
--wifi, --cellular   whether each is on at the start: Wi-Fi is, mobile data is not
--inspect-network    record what the app sends and receives from its start (the `http` command)
--no-inspect-network start apksim without its network inspector
--firebase-emulator auth=none
                     leave the app's Firebase Auth on the real one, as --firebase-live does, instead of
                     the simulator's own emulator; auth=builtin has the emulator with --firebase-live
--network-replay HAR answer the app's requests from a recording; one it lacks gets a 599
--project DIR        the app's Gradle build: the `reload` command builds the APK again and starts the
                     app on it, its data kept. --module (app) and --variant (debug) say which APK
--live               with --project: reload after every edit to the sources
--findings RULES     report what is wrong with each screen, and a crash, as `finding` events: all, a
                     group (a11y) or a rule (a11y.contrast), comma-separated; --findings-ignore
                     leaves some off
--strict-mode        Android's StrictMode on the app from its start (the `strictMode` command)
--detect-leaks       analyse the activities that the app closed and still holds, as `leaks` events
--privacy-canaries   mark the device's id, clipboard and place, and follow them (the `privacy`
                     command), in app data of its own; reads of personal data are listed as well
--screen-reader      start with the screen reader on (the `screenReader` command)
--state FILE         a device's state (JSON or YAML, repeatable): each section is a command and its
                     arguments, applied before the first screen; --state-device (phone) is the name
                     that its `devices` may have more for. Its `clock` is --clock and --timezone here
--audio MODE         host plays the app's sound on this computer (with --window the default), mute
                     only keeps its time and serves the `audio` command (the default without), none
                     leaves the app without sound and its decoders; --audio-record FILE writes a WAV
--frames FILE        write the live screen to FILE, in the desktop window's shared frame format
--host-events DIR    say what the app asks of this computer (a link, a share, a file picker, what it
                     copies) as the simulator's `handoff`, `pick` and `clipboard` events, with
                     copies of what it shares in DIR
--window             show the app in the simulator's desktop window
--keep-alive         when the app ends, say so (an `exit` event) and wait for `restart` or `quit`
--relaunch           when the app finishes, start it again with its data, and when Back leaves it,
                     open it again, unless --launcher gives it a home screen
--no-control         read no commands: run until the window is closed or the app ends"""
  }
}
