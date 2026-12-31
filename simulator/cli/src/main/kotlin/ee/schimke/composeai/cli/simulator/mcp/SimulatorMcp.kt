package ee.schimke.composeai.cli.simulator.mcp

import ee.schimke.composeai.cli.simulator.AdbBridge
import ee.schimke.composeai.cli.simulator.AttachCommand
import ee.schimke.composeai.cli.simulator.LaunchTopology
import ee.schimke.composeai.cli.simulator.LocalShare
import ee.schimke.composeai.cli.simulator.aglose.AgloseLaunch
import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import ee.schimke.composeai.cli.simulator.mcp.protocol.CallToolResult
import ee.schimke.composeai.cli.simulator.mcp.protocol.ContentBlock
import ee.schimke.composeai.cli.simulator.mcp.protocol.ReadResourceResult
import ee.schimke.composeai.cli.simulator.mcp.protocol.ResourceContents
import ee.schimke.composeai.cli.simulator.mcp.protocol.ResourceDescriptor
import ee.schimke.composeai.cli.simulator.mcp.protocol.ToolDef
import ee.schimke.composeai.cli.simulator.remote.RemoteServer
import java.io.BufferedWriter
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * An Android app running in Robolectric's simulator, driven by the agent: the `simulator_*` tools
 * over this distribution's `android-simulator <apk> --control stdio` (`docs/SIMULATOR.md`).
 *
 * - `simulator_launch` starts the CLI on an APK and waits for its `ready` event. The window stays
 *   up unless `headless` (`--window`, since the CLI gives a control channel none by default), so
 *   the person watches the agent work (the CLI draws each tap and swipe over it); with no display
 *   the CLI runs headless anyway.
 * - `simulator_command` sends one control-channel command (tap, swipe, text, back, hierarchy,
 *   startActivity, startService, broadcast, query, …) and returns its result, plus the events the
 *   app produced since the last call (activities resumed, services started, unhandled intents).
 * - `simulator_screenshot` returns the display as an image.
 * - `simulator_logs` returns the tail of the simulator's log (the app's logcat, Robolectric).
 * - `simulator_restart` starts the app again in a fresh simulator JVM, keeping its data unless
 *   asked not to; `simulator_update` does the same with another APK (a rebuild), as `adb install
 *   -r` would. Both are the CLI's own `restart` / `update` commands, so the session, its id and the
 *   window's place survive, and both report where the time went.
 * - `simulator_stop` ends a simulator; all of them end with the server.
 *
 * With `pair`, one simulator id is a phone and its paired watch (`launch --pair`): `device` picks
 * which one a command, screenshot or log read is for, every event carries its `device`, and every
 * log line starts with `[phone]` or `[watch]`.
 *
 * Each simulator is one CLI child process speaking JSON lines; stderr (the app's logs) is kept as a
 * bounded tail for error reports and `simulator_logs`. Opens no socket, so it adds nothing to the
 * layer rule.
 */
class SimulatorMcp(
  /**
   * Starts `compose-preview <args>` in a directory (the build it launches from, else this server's
   * own); a seam so tests need neither the CLI nor a JVM.
   */
  private val start: (List<String>, File?) -> Process = defaultStarter(),
  private val readyTimeoutMs: Long = TimeUnit.MINUTES.toMillis(5),
  private val commandTimeoutMs: Long = TimeUnit.MINUTES.toMillis(1),
  /** Runs `adb <args>`; a seam so tests need no SDK. */
  private val adb: (List<String>, Long) -> AdbRun = defaultAdb(),
  /**
   * Compiles a `simulator_reload`'s edited `files` through the preview build (the server's
   * `notify_file_changed`), so the reload can take the classes it wrote instead of running Gradle.
   * Answers null when every file was compiled and each compile succeeded, else why not (reported as
   * `precompileSkipped`); the seam itself is null when the server has no preview build.
   */
  private val precompile: ((List<String>) -> String?)? = null,
  /**
   * Discovery file for the loopback HTTP sidebar bridge
   * (`~/.cache/composeai/simulator-bridge.json`). Null disables the bridge server (e.g. in unit
   * tests that do not need HTTP).
   */
  private val bridgeFile: File? = SimulatorBridgeServer.defaultBridgeFile(),
  /**
   * Timeout for best-effort initial frame capture embedded into `simulator_launch`'s UI-only
   * `_meta`; 0 disables initial capture.
   */
  private val initialScreenshotTimeoutMs: Long = DEFAULT_INITIAL_SCREENSHOT_TIMEOUT_MS,
  /**
   * How long a running simulator may sit unused before being shut down (`0` = disabled). Defaults
   * to 5 minutes (`composeai.mcp.simulatorIdleTimeoutMs` /
   * `COMPOSE_PREVIEW_SIMULATOR_IDLE_TIMEOUT_MS`).
   */
  private val idleTimeoutMs: Long = defaultIdleTimeoutMs(),
  /**
   * Expose each launched app's App Functions as tools of their own ([AppFunctionTools]) unless a
   * launch says `appFunctions: false`; off by default, when a launch opts in with `appFunctions:
   * true`. `mcp serve --app-functions` / `ANDROID_SIMULATOR_MCP_APP_FUNCTIONS=1`.
   */
  private val appFunctions: Boolean = defaultAppFunctions(),
  /** Sends `notifications/tools/list_changed`: the App Functions tools came or went. */
  private val onToolsChanged: () -> Unit = {},
  /**
   * The directories `simulator_targets` looks for built APKs in: the client's MCP roots, else this
   * server's working directory.
   */
  private val roots: suspend () -> List<File> = { emptyList() },
  /** Where launched APKs are remembered for `simulator_targets`; null remembers none. */
  recentFile: File? = ApkTargets.defaultRecentFile(bridgeFile),
) {

  private val apkTargets = ApkTargets(recentFile)

  /** The sessions on this machine that [ATTACH] can join ([LocalShare.running]); a test seam. */
  internal var localSessions: () -> List<LocalShare.Running> = { LocalShare.running() }

  private val simulators = ConcurrentHashMap<String, Simulator>()
  /** Which interactive view of each simulator is live, when several show it. */
  private val viewerLease = ViewerLease()
  private val exitedSimulators =
    object : LinkedHashMap<String, Simulator>(16, 0.75f, false) {
      override fun removeEldestEntry(eldest: Map.Entry<String, Simulator>): Boolean =
        size > MAX_EXITED_SIMULATORS
    }
  private val nextId = AtomicLong(1)
  private val bridgeLock = Any()
  @Volatile private var bridgeServer: SimulatorBridgeServer? = null
  private val idleReaperLock = Any()
  @Volatile private var idleReaper: java.util.concurrent.ScheduledExecutorService? = null
  @Volatile private var shutdownCalled = false

  /** Each simulator's App Functions, by simulator id, and the tools they make. */
  private val appFunctionEntries = ConcurrentHashMap<String, List<AppFunctionTools.Entry>>()
  @Volatile private var appFunctionTools: Map<String, AppFunctionTools.Tool> = emptyMap()
  private val appFunctionLock = Any()

  internal val bridgePort: Int?
    get() = bridgeServer?.port

  internal val bridgeToken: String?
    get() = bridgeServer?.authToken

  internal fun readViewerHtml(): String = viewerHtml

  internal fun activeSimulatorSummaries(): List<JsonObject> =
    simulators.values
      .sortedBy { it.id }
      .map { sim ->
        buildJsonObject {
          put("id", sim.id)
          put("apk", sim.apk)
          put("running", true)
          val devices = sim.deviceList()
          if (devices.isNotEmpty()) {
            putJsonArray("devices") { devices.forEach { add(JsonPrimitive(it)) } }
          }
          sim.ready.getNow(null)?.let { put("info", it) }
        }
      }

  private fun syncBridge() {
    val file = bridgeFile ?: return
    synchronized(bridgeLock) {
      if (simulators.isNotEmpty()) {
        val srv = bridgeServer ?: SimulatorBridgeServer(this, file).also { bridgeServer = it }
        srv.writeDiscoveryFile()
      } else {
        bridgeServer?.writeDiscoveryFile()
      }
    }
  }

  fun toolDefs(): List<ToolDef> =
    listOf(
      openTool,
      launchTool,
      attachTool,
      commandTool,
      screenshotTool,
      watchfaceSnapshotTool,
      logsTool,
      restartTool,
      updateTool,
      reloadTool,
      adbTool,
      stopTool,
      targetsTool,
    ) + appFunctionTools.values.map { it.def }

  fun resourceDescriptors(): List<ResourceDescriptor> =
    listOf(
      ResourceDescriptor(
        uri = VIEWER_URI,
        name = "Android Simulator",
        description =
          "Interactive Android Simulator display for tapping, swiping, typing, reloading, and " +
            "inspecting a running app.",
        mimeType = MCP_APP_MIME_TYPE,
        meta = resourceMeta(),
      ),
      ResourceDescriptor(
        uri = SNAPSHOT_URI,
        name = "Android Simulator snapshot",
        description =
          "The simulator as a launch left it, for a chat card: one frame, no polling. " +
            "\"Go live\" turns it into the interactive view.",
        mimeType = MCP_APP_MIME_TYPE,
        meta = resourceMeta(),
      ),
    )

  fun readResource(uri: String): ReadResourceResult? {
    val html =
      when (uri) {
        VIEWER_URI -> viewerHtml
        SNAPSHOT_URI -> snapshotHtml
        else -> return null
      }
    return ReadResourceResult(
      contents =
        listOf(
          ResourceContents.Text(
            uri = uri,
            mimeType = MCP_APP_MIME_TYPE,
            text = html,
            meta = resourceMeta(),
          ),
        ),
    )
  }

  suspend fun handle(name: String, args: JsonObject): CallToolResult? =
    when (LEGACY_NAMES[name] ?: name) {
      OPEN -> open(args)
      LAUNCH -> launch(args)
      ATTACH -> attach(args)
      COMMAND -> withContext(Dispatchers.IO) { withActiveOp(args) { command(args) } }
      SCREENSHOT -> withContext(Dispatchers.IO) { withActiveOp(args) { screenshot(args) } }
      WATCHFACE_SNAPSHOT ->
        withContext(Dispatchers.IO) { withActiveOp(args) { watchfaceSnapshot(args) } }
      LOGS -> withContext(Dispatchers.IO) { withActiveOp(args) { logs(args) } }
      RESTART ->
        withContext(Dispatchers.IO) { withActiveOp(args) { replace(RESTART, "restart", args) } }
      UPDATE ->
        withContext(Dispatchers.IO) { withActiveOp(args) { replace(UPDATE, "update", args) } }
      RELOAD -> withContext(Dispatchers.IO) { withActiveOp(args) { reload(args) } }
      ADB -> withContext(Dispatchers.IO) { withActiveOp(args) { adb(args) } }
      STOP -> withContext(Dispatchers.IO) { stop(args) }
      TARGETS -> targets()
      else -> appFunctionTools[name]?.let { callAppFunction(it, args) }
    }

  private inline fun <T> withActiveOp(args: JsonObject, block: () -> T): T {
    val sim = simulator(args)
    sim?.beginOp()
    return try {
      block()
    } finally {
      sim?.endOp()
    }
  }

  fun shutdown() {
    shutdownCalled = true
    synchronized(idleReaperLock) {
      idleReaper?.shutdownNow()
      idleReaper = null
    }
    simulators.values.forEach { it.close() }
    simulators.clear()
    synchronized(appFunctionLock) {
      appFunctionEntries.clear()
      appFunctionTools = emptyMap()
    }
    synchronized(bridgeLock) {
      bridgeServer?.close()
      bridgeServer = null
    }
  }

  private fun ensureIdleReaperStarted() {
    if (idleTimeoutMs <= 0L || shutdownCalled || idleReaper != null) return
    synchronized(idleReaperLock) {
      if (shutdownCalled || idleReaper != null) return
      val periodMs = minOf(30_000L, maxOf(100L, idleTimeoutMs / 2))
      val exec =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
          Thread(r, "mcp-simulator-idle-reaper").apply { isDaemon = true }
        }
      exec.scheduleWithFixedDelay(
        { runCatching { reapIdleSimulators() } },
        periodMs,
        periodMs,
        TimeUnit.MILLISECONDS,
      )
      idleReaper = exec
    }
  }

  internal fun reapIdleSimulators(nowNanos: Long = System.nanoTime()): Int {
    if (idleTimeoutMs <= 0L) return 0
    val thresholdNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs)
    var stopped = 0
    for ((id, sim) in simulators.entries.toList()) {
      // Someone else's session costs this server nothing, and is not its to end.
      if (sim.hasInFlightOps() || sim.attached) continue
      val idleNanos = nowNanos - sim.lastUsedNanos
      if (idleNanos >= thresholdNanos && !sim.hasInFlightOps() && simulators.remove(id, sim)) {
        val idleSecs = TimeUnit.NANOSECONDS.toSeconds(idleNanos)
        System.err.println("android-simulator mcp: stopping idle simulator $id after ${idleSecs}s")
        runCatching { sim.close() }
        dropAppFunctions(id)
        stopped++
      }
    }
    if (stopped > 0) {
      syncBridge()
    }
    return stopped
  }

  // -----------------------------------------------------------------------------------------------

  /**
   * Serves [OPEN]: opens or exposes the interactive simulator view in hosts supporting MCP App
   * entrypoints (Antigravity's Auxiliary Pane / side pane and OpenAI / Codex global entrypoints).
   *
   * When no simulator is currently running, returns an idle status (isError = false) so the MCP App
   * opens into its ready/idle state. When a simulator is running, returns its summary and initial
   * screenshot(s) embedded in `_meta`.
   */
  private suspend fun open(args: JsonObject): CallToolResult {
    val simId = args.string("simulator")
    val requestedDevice = args.string("device")
    val simulator =
      if (simId != null) {
        simulators[simId]
      } else {
        simulators.values.singleOrNull() ?: simulators.values.minByOrNull { it.id }
      }

    if (simulator == null || simulator.exited) {
      val summaries = activeSimulatorSummaries()
      val structured = buildJsonObject {
        put("running", false)
        put(
          "message",
          if (simId != null) "Simulator $simId is not running."
          else "No Android simulator is currently running. Use simulator_launch to start an app.",
        )
        if (summaries.isNotEmpty()) {
          putJsonArray("simulators") { summaries.forEach { add(it) } }
        }
      }
      val meta = buildJsonObject {
        putJsonObject(RESULT_META_KEY) {
          put("action", "open")
          put("running", false)
          if (simId != null) put("simulator", simId)
        }
      }
      return ok(structured, meta)
    }

    val initialShots =
      if (initialScreenshotTimeoutMs > 0) {
        withContext(Dispatchers.IO) { captureInitialScreenshots(simulator) }
      } else {
        emptyMap()
      }
    val singlePng = if (simulator.deviceList().isEmpty()) initialShots[""] else null
    val multiShots = if (simulator.deviceList().isNotEmpty()) initialShots else emptyMap()

    val structured = buildJsonObject {
      put("simulator", simulator.id)
      put("running", true)
      put("apk", simulator.apk)
      val devices = simulator.deviceList()
      if (devices.isNotEmpty()) {
        putJsonArray("devices") { devices.forEach { add(JsonPrimitive(it)) } }
      }
      simulator.ready.getNow(null)?.let { put("info", it) }
    }

    val meta =
      simulatorResultMeta(
        simulator,
        action = "open",
        running = true,
        device = requestedDevice,
        pngBase64 = singlePng,
        screenshots = multiShots,
      )

    return ok(structured, meta)
  }

  /**
   * Waits for `ready` without holding a thread, so a host cancelling the call cancels the wait; the
   * child is then closed rather than left running with an id nobody received. The simulator is
   * registered only once launched, after the last point the call can be cancelled.
   */
  private suspend fun launch(args: JsonObject): CallToolResult {
    val project = args.string("project")?.let { File(it).absoluteFile }
    if (project != null && !project.isDirectory) {
      return error("simulator_launch: no such project directory: $project")
    }
    val apk = args.string("apk")
    val adbDevice = args.boolean("adb") == true
    val formFactor = args.string("formFactor")
    val rawWatchface = args.string("watchface")
    if (
      apk == null && project == null && !adbDevice && rawWatchface == null && formFactor == null
    ) {
      return error(
        "simulator_launch: `apk` (a path), `project` (a Gradle build), `watchface`, or " +
          "`formFactor` is required, unless `adb` starts a device with nothing installed.",
      )
    }
    if (adbDevice && args.boolean("live") == true) {
      return error(
        "simulator_launch: `adb` installs the `project` build once; drop `live` (or `adb`).",
      )
    }
    val file = apk?.let { File(it).absoluteFile }
    if (file != null && !file.isFile) return error("simulator_launch: no such APK: $file")
    val watchfaceFile =
      rawWatchface?.takeIf { it.endsWith(".apk", ignoreCase = true) }?.let { File(it).absoluteFile }
    if (watchfaceFile != null && !watchfaceFile.isFile) {
      return error("simulator_launch: no such watchface APK: $watchfaceFile")
    }
    val watchfaceArg = watchfaceFile?.path ?: rawWatchface
    val rawDwfRuntime = args.string("dwfRuntime")
    val dwfRuntimeArg =
      when {
        rawDwfRuntime == null -> null
        rawDwfRuntime.equals("auto", ignoreCase = true) -> "auto"
        else -> {
          val runtimeFile = File(rawDwfRuntime).absoluteFile
          if (!runtimeFile.isFile) {
            return error("simulator_launch: no such DWF runtime APK: $runtimeFile")
          }
          runtimeFile.path
        }
      }
    val installs =
      (args["install"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?.map { File(it).absoluteFile }
        .orEmpty()
    for (extra in installs) {
      if (!extra.isFile) return error("simulator_launch: no such APK to install: $extra")
    }
    val pair = args.string("pair")?.let { File(it).absoluteFile }
    if (pair != null && !pair.isFile) return error("simulator_launch: no such APK to pair: $pair")
    val pairModule = args.string("pairModule")?.takeIf { it.isNotBlank() }
    if (pairModule != null) {
      if (project == null) {
        return error("simulator_launch: `pairModule` requires `project` (the Gradle build).")
      }
      if (pair != null) {
        return error("simulator_launch: pass either `pair` or `pairModule`, not both.")
      }
      if (adbDevice) {
        return error("simulator_launch: `adb` runs one device; drop `pairModule`.")
      }
    }
    val hasPair = pair != null || pairModule != null
    val pairApksim =
      when (val backend = args.string("pairBackend")) {
        null,
        "robolectric" -> false
        "apksim" -> true
        else ->
          return error("simulator_launch: unknown pairBackend $backend (robolectric or apksim)")
      }
    if (pairApksim) {
      if (pair == null)
        return error("simulator_launch: pairBackend apksim needs `pair` (the watch APK).")
      if (args.boolean("experimental") != true) {
        return error(
          "simulator_launch: pairBackend apksim pairs the watch only with `experimental: true` " +
            "(it relies on undocumented apksim internals and may break on any `android update`).",
        )
      }
    }
    val backend = args.string("backend")
    if (backend != null && backend !in BACKENDS) {
      return error("simulator_launch: unknown backend $backend (${BACKENDS.joinToString()})")
    }
    val apksim = backend == LaunchTopology.APKSIM
    if (apksim) {
      if (file == null) return error("simulator_launch: backend apksim needs `apk`.")
      args.string("formFactor")?.let { form ->
        if (form !in LaunchTopology.APKSIM_PROFILES) {
          return error(
            "simulator_launch: backend apksim has no $form profile; it runs " +
              "${LaunchTopology.APKSIM_PROFILES.keys.joinToString()}.",
          )
        }
      }
      val unsupported = args.keys - APKSIM_LAUNCH_ARGS
      if (unsupported.isNotEmpty()) {
        return error(
          "simulator_launch: backend apksim does not take ${unsupported.sorted().joinToString()}; " +
            "it takes ${APKSIM_LAUNCH_ARGS.sorted().joinToString()}. Leave `backend` out to run " +
            "the app in the Robolectric simulator instead.",
        )
      }
    }
    val adbBackend = backend == AdbBridge.BACKEND
    if (adbBackend) {
      if (file == null) return error("simulator_launch: backend adb needs `apk`.")
      val unsupported = args.keys - ADB_LAUNCH_ARGS
      if (unsupported.isNotEmpty()) {
        return error(
          "simulator_launch: backend adb does not take ${unsupported.sorted().joinToString()}; " +
            "it takes ${ADB_LAUNCH_ARGS.sorted().joinToString()}.",
        )
      }
    }
    val aglose = backend == AgloseLaunch.BACKEND
    val exposeAppFunctions =
      !apksim && !adbBackend && !aglose && (args.boolean("appFunctions") ?: appFunctions)
    val cliArgs =
      if (apksim) apksimBridgeArgs(file!!, args)
      else if (adbBackend) adbBridgeArgs(file!!, args)
      else
        buildList {
          file?.let { add(it.path) }
          project?.let { addAll(listOf("--project", it.path)) }
          args.string("module")?.let { addAll(listOf("--module", it)) }
          pairModule?.let { addAll(listOf("--pair-module", it)) }
          args.string("variant")?.let { addAll(listOf("--variant", it)) }
          if (args.boolean("live") == true) add("--live")
          when (args.boolean("standby")) {
            true -> add("--standby")
            false -> add("--no-standby")
            null -> {}
          }
          (args["gradleArgs"] as? JsonArray)?.forEach { arg ->
            (arg as? JsonPrimitive)?.contentOrNull?.let { addAll(listOf("--gradle-arg", it)) }
          }
          // The CLI refuses, by name, what this backend cannot do. Left out, it chooses, and may
          // choose apksim, which has no App Functions.
          (backend ?: LaunchTopology.ROBOLECTRIC.takeIf { exposeAppFunctions })?.let {
            addAll(listOf("--backend", it))
          }
          if (adbDevice) add("--adb")
          formFactor?.let { addAll(listOf("--form-factor", it)) }
          add("--control")
          add("stdio")
          // The CLI gives an agent's control channel no window unless asked for one; these tools
          // show one by default, so the person can watch, and the CLI still runs without one when
          // there is no display. An adb device is shown by Android Studio instead.
          when {
            args.boolean("headless") == true -> add("--headless")
            !adbDevice -> add("--window")
          }
          if (args.boolean("showAgent") == false) add("--hide-agent")
          args.string("findings")?.let { addAll(listOf("--findings", it)) }
          args.string("findingsIgnore")?.let { addAll(listOf("--findings-ignore", it)) }
          if (args.boolean("screenReader") == true) add("--screen-reader")
          if (args.boolean("dontKeepActivities") == true) add("--dont-keep-activities")
          if (args.boolean("detectLeaks") == true) add("--detect-leaks")
          if (args.boolean("strictMode") == true) add("--strict-mode")
          args.string("logNetwork")?.let { addAll(listOf("--log-network", it)) }
          args.string("qualifiers")?.let { addAll(listOf("--qualifiers", it)) }
          args.string("fontScale")?.let { addAll(listOf("--font-scale", it)) }
          args.string("cutout")?.let { addAll(listOf("--cutout", it)) }
          // App Functions are API 36's, which the default level (37) has.
          args.int("sdk")?.let { addAll(listOf("--sdk", it.toString())) }
          args.string("network")?.let { addAll(listOf("--network", it)) }
          args.string("location")?.let { addAll(listOf("--location", it)) }
          args.string("networkReplay")?.let { addAll(listOf("--network-replay", it)) }
          args.string("networkReplayMiss")?.let { addAll(listOf("--network-replay-miss", it)) }
          args.string("fromSnapshot")?.let { addAll(listOf("--from-snapshot", it)) }
          args.string("java")?.let { addAll(listOf("--java", it)) }
          args.string("dataLayer")?.let { addAll(listOf("--data-layer", it)) }
          args.string("fingerprint")?.let { addAll(listOf("--fingerprint", it)) }
          (args["props"] as? JsonArray)?.forEach { prop ->
            (prop as? JsonPrimitive)?.contentOrNull?.let { addAll(listOf("--prop", it)) }
          }
          pair?.let { addAll(listOf("--pair", it.path)) }
          if (pairApksim) addAll(listOf("--backend", "watch=apksim"))
          if (args.boolean("experimental") == true) add("--experimental")
          args.string("pairQualifiers")?.let { addAll(listOf("--pair-qualifiers", it)) }
          args.string("firebaseEmulator")?.let { addAll(listOf("--firebase-emulator", it)) }
          if (args.boolean("firebaseLive") == true) add("--firebase-live")
          args.string("firebaseProject")?.let { addAll(listOf("--firebase-project", it)) }
          installs.forEach { addAll(listOf("--install", it.path)) }
          watchfaceArg?.let { addAll(listOf("--watchface", it)) }
          dwfRuntimeArg?.let { addAll(listOf("--dwf-runtime", it)) }
          when (args.boolean("themeFromWatchface")) {
            true -> add("--theme-from-watchface")
            false -> add("--no-theme-from-watchface")
            null -> {}
          }
          args.string("playServices")?.let { addAll(listOf("--play-services", it)) }
          args.string("wearCompanion")?.let { addAll(listOf("--wear-companion", it)) }
          if (args.boolean("launcher") == true) add("--launcher")
          (args["widgets"] as? JsonArray)?.forEach { widget ->
            (widget as? JsonPrimitive)?.contentOrNull?.let { addAll(listOf("--widget", it)) }
          }
          (args["tiles"] as? JsonArray)?.forEach { tile ->
            (tile as? JsonPrimitive)?.contentOrNull?.let { addAll(listOf("--tile", it)) }
          }
          (args["displays"] as? JsonArray)?.forEach { display ->
            (display as? JsonPrimitive)?.contentOrNull?.let { addAll(listOf("--display", it)) }
          }
        }
    val dirAnchor = file ?: watchfaceFile ?: installs.firstOrNull()
    val process =
      try {
        withContext(Dispatchers.IO) { start(cliArgs, launchDirectory(project, dirAnchor)) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        return error("simulator_launch: could not start android-simulator: ${e.message}")
      }
    val id = "sim-${nextId.getAndIncrement()}"
    val expectedReadies = if (adbDevice) 1 else (if (hasPair) 2 else 1) + installs.size
    val simulator =
      Simulator(
        id,
        file?.name
          ?: watchfaceFile?.name
          ?: project?.name
          ?: if (adbDevice) "device" else (formFactor ?: "app"),
        process,
        devices = if (hasPair && installs.isEmpty()) PAIRED else emptySet(),
        expectedReadies = expectedReadies,
        onExit = { exited -> forget(id, exited) },
      )
    simulator.exposeAppFunctions = exposeAppFunctions
    val ready =
      try {
        withTimeout(readyTimeoutMs) { simulator.ready.await() }
      } catch (e: TimeoutCancellationException) {
        withContext(Dispatchers.IO) { simulator.close() }
        return notStarted(simulator, "no `ready` within ${readyTimeoutMs / 1000}s")
      } catch (e: CancellationException) {
        withContext(NonCancellable + Dispatchers.IO) { simulator.close() }
        throw e
      } catch (e: Exception) {
        withContext(Dispatchers.IO) { simulator.close() }
        return notStarted(simulator, "$e")
      }
    // With adb and an APK (given, or built from `project`) the device boots first and installs it
    // after, as `adb install` would: the launch answers once it is installed (or failed to be).
    val installing = file?.name ?: project?.let { "the ${it.name} build" }
    val installed =
      if (adbDevice && installing != null) {
        try {
          withTimeout(readyTimeoutMs) { simulator.install.await() }
        } catch (e: TimeoutCancellationException) {
          withContext(Dispatchers.IO) { simulator.close() }
          return notStarted(
            simulator,
            "$installing not installed within ${readyTimeoutMs / 1000}s",
          )
        } catch (e: CancellationException) {
          withContext(NonCancellable + Dispatchers.IO) { simulator.close() }
          throw e
        } catch (e: Exception) {
          withContext(Dispatchers.IO) { simulator.close() }
          return notStarted(simulator, "$e")
        }
      } else null
    if (adbDevice) {
      // Announced as the device comes up; an older CLI without the event just has no `device`.
      runCatching { withTimeout(DEVICE_EVENT_MS) { simulator.deviceInfo.await() } }
    }
    if (installed?.string("event") == "installFailed") {
      withContext(Dispatchers.IO) { simulator.close() }
      return notStarted(simulator, "installing $installing failed: ${installed.string("error")}")
    }
    simulator.touch()
    simulators[id] = simulator
    file?.let { withContext(Dispatchers.IO) { apkTargets.recordLaunch(it) } }
    if (simulator.exited && simulators.remove(id, simulator)) {
      synchronized(exitedSimulators) { exitedSimulators[id] = simulator }
    } else {
      ensureIdleReaperStarted()
    }
    syncBridge()
    val exposed =
      if (exposeAppFunctions && !simulator.exited) {
        withContext(Dispatchers.IO) { refreshAppFunctions(simulator) }
      } else null
    val events = simulator.drainEvents()
    val result = buildJsonObject {
      put("simulator", id)
      put("info", ready)
      exposed?.let { put("appFunctions", it) }
      simulator.device?.let { put("device", it) }
      installed?.string("package")?.let { put("installed", it) }
      bridgePort?.let { put("bridgePort", it) }
      // The CLI's `conversion` event: whether the APK's classes came from its cache, and the cost.
      val conversions = events.filter { (it as? JsonObject)?.string("event") == "conversion" }
      if (conversions.isNotEmpty()) {
        put(
          "conversion",
          if (!hasPair && installs.isEmpty()) conversions.first() else JsonArray(conversions),
        )
      }
      put("events", events)
    }
    // The simulator is registered from here on: a client that cancels the call during the capture
    // never gets its id, so the simulator is unregistered and closed rather than left for the idle
    // reaper. The capture blocks on replies, so it runs interruptibly to end on cancellation.
    val initialShots =
      try {
        if (!simulator.exited && initialScreenshotTimeoutMs > 0L) {
          runInterruptible(Dispatchers.IO) { captureInitialScreenshots(simulator) }
        } else {
          emptyMap()
        }
      } catch (e: CancellationException) {
        simulators.remove(id, simulator)
        // Inside the non-cancellable block: returning to a cancelled caller's dispatcher throws, so
        // a refresh after it would be skipped and the bridge would still advertise the simulator.
        withContext(NonCancellable + Dispatchers.IO) {
          simulator.close()
          syncBridge()
        }
        throw e
      }
    val singlePng = if (simulator.deviceList().isEmpty()) initialShots[""] else null
    val multiShots = if (simulator.deviceList().isNotEmpty()) initialShots else emptyMap()
    return ok(
      result,
      simulatorResultMeta(
        simulator,
        action = "launch",
        running = !simulator.exited,
        pngBase64 = singlePng,
        screenshots = multiShots,
      ),
    )
  }

  /**
   * Serves [ATTACH]: joins a session someone else has open, as a client beside them rather than its
   * owner. A `link` is one a person shared from a server's page; otherwise it is a simulator on
   * this machine ([LocalShare]). The child only carries the channel: ending it leaves the session.
   */
  private suspend fun attach(args: JsonObject): CallToolResult {
    val link = args.string("link")
    val wanted = args.string("session")
    if (link != null && wanted != null) {
      return error("simulator_attach: give `link` or `session`, not both.")
    }
    val name = args.string("name") ?: LocalShare.AGENT
    val label: String
    val cliArgs: List<String>
    if (link != null) {
      runCatching { RemoteServer.agentLink(link) }
        .onFailure {
          return error("simulator_attach: ${it.message}")
        }
      label = "shared session"
      // The link goes over stdin: an argument shows in the process list, and it holds a token.
      cliArgs = listOf("remote", "attach", "-", "--name", name)
    } else {
      val others = withContext(Dispatchers.IO) { localSessions().filterNot { startedHere(it.pid) } }
      val session =
        AttachCommand.pick(others, wanted).getOrElse {
          return CallToolResult(
            content = listOf(ContentBlock.Text("simulator_attach: ${it.message}")),
            isError = true,
            structuredContent =
              buildJsonObject {
                putJsonArray("sessions") { others.forEach { s -> add(s.json()) } }
              },
          )
        }
      label = session.name
      cliArgs = listOf("attach", "${session.pid}", "--name", name)
    }
    val process =
      try {
        withContext(Dispatchers.IO) {
          start(cliArgs, null).also { child ->
            if (link != null) {
              child.outputStream.write("${link.trim()}\n".toByteArray())
              child.outputStream.flush()
            }
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        return error("simulator_attach: could not start android-simulator: ${e.message}")
      }
    val id = "sim-${nextId.getAndIncrement()}"
    val simulator =
      Simulator(id, label, process, onExit = { exited -> forget(id, exited) }, attached = true)
    val ready =
      try {
        withTimeout(ATTACH_TIMEOUT_MS) { simulator.ready.await() }
      } catch (e: TimeoutCancellationException) {
        withContext(Dispatchers.IO) { simulator.close() }
        return error(
          "simulator_attach: joined, but no app was ready within " +
            "${ATTACH_TIMEOUT_MS / 1000}s; try again once it is on screen.\n" +
            simulator.stderrTail(),
        )
      } catch (e: CancellationException) {
        withContext(NonCancellable + Dispatchers.IO) { simulator.close() }
        throw e
      } catch (e: Exception) {
        withContext(Dispatchers.IO) { simulator.close() }
        return error("simulator_attach: could not join.\n" + simulator.stderrTail())
      }
    simulator.touch()
    simulators[id] = simulator
    if (simulator.exited) forget(id, simulator)
    syncBridge()
    return ok(
      buildJsonObject {
        put("simulator", id)
        put("attached", label)
        put("info", ready)
        put("events", simulator.drainEvents())
      },
      simulatorResultMeta(simulator, action = "attach", running = !simulator.exited),
    )
  }

  /** Whether this server launched process [pid], so that its simulators need no joining. */
  private fun startedHere(pid: Long): Boolean {
    val self = ProcessHandle.current().pid()
    return generateSequence(ProcessHandle.of(pid).orElse(null)) { it.parent().orElse(null) }
      .any { it.pid() == self }
  }

  /** [exited] ended on its own: kept a while for its last lines. */
  private fun forget(id: String, exited: Simulator) {
    viewerLease.forget(id)
    if (simulators.remove(id, exited)) {
      synchronized(exitedSimulators) { exitedSimulators[id] = exited }
      syncBridge()
    }
    dropAppFunctions(id)
  }

  /** The `apksim-bridge` command line for a `backend: apksim` launch. */
  private fun apksimBridgeArgs(apk: File, args: JsonObject): List<String> = buildList {
    add("apksim-bridge")
    add(apk.path)
    LaunchTopology.APKSIM_PROFILES[args.string("formFactor")]?.let {
      addAll(listOf("--profile", it))
    }
    if (args.boolean("fresh") == true) add("--fresh")
    if (args.boolean("headless") != true) add("--window")
  }

  /** The `adb-bridge` command line for a `backend: adb` launch. */
  private fun adbBridgeArgs(apk: File, args: JsonObject): List<String> = buildList {
    add("adb-bridge")
    add(apk.path)
    args.string("serial")?.let { addAll(listOf("--serial", it)) }
    if (args.boolean("fresh") == true) add("--fresh")
    if (args.boolean("uninstall") == true) add("--uninstall")
  }

  private fun captureInitialScreenshots(simulator: Simulator): Map<String, String> {
    val devices = simulator.deviceList()
    val targets = if (devices.isEmpty()) listOf<String?>(null) else devices
    val captured = LinkedHashMap<String, String>()
    for (dev in targets) {
      if (simulator.exited) break
      val payload = buildJsonObject {
        put("cmd", "screenshot")
        dev?.let { put("device", it) }
      }
      val reply = simulator.send(payload, initialScreenshotTimeoutMs)
      if (reply is Reply.Ok) {
        reply.result
          .string("png")
          ?.takeIf { it.isNotBlank() }
          ?.let { png -> captured[dev ?: ""] = png }
      }
    }
    return captured
  }

  /**
   * Where the CLI runs: the `project`, else the build holding the APK. The CLI finds the SDK from
   * `local.properties` above its working directory, which for a server started outside the checkout
   * (a Claude Code session opened above it) is not the app's build.
   */
  private fun launchDirectory(project: File?, apk: File?): File? =
    project ?: apk?.parentFile?.let(::enclosingBuild)

  /**
   * The nearest directory at or above [start] with a Gradle settings file, stopping at the git
   * worktree's root: the build an APK under `app/build/outputs/` came from.
   */
  private fun enclosingBuild(start: File): File? {
    var dir: File? = start.absoluteFile.normalize()
    while (dir != null) {
      if (GRADLE_SETTINGS.any { File(dir, it).isFile }) return dir
      if (File(dir, ".git").exists()) return null
      dir = dir.parentFile
    }
    return null
  }

  private fun notStarted(simulator: Simulator, cause: String): CallToolResult =
    error(
      "simulator_launch: the simulator did not start ($cause).\n" + simulator.stderrTail(),
    )

  private fun command(args: JsonObject): CallToolResult {
    val simulator = simulator(args) ?: return noSimulator()
    val cmd = args.string("cmd") ?: return error("simulator_command: `cmd` is required.")
    val payload = buildJsonObject {
      for ((key, value) in args) if (key != "simulator") put(key, value)
      put("cmd", cmd)
    }
    return when (val reply = simulator.send(payload, commandTimeoutMs)) {
      is Reply.Ok ->
        ok(
          buildJsonObject {
            put("result", reply.result)
            put("events", simulator.drainEvents())
          },
          simulatorResultMeta(
            simulator,
            action = cmd,
            running = true,
            device = args.string("device") ?: reply.device,
            mark = actionMark(cmd, args, reply.result),
          ),
        )
      is Reply.Failed ->
        error(
          "$cmd: ${reply.message}" + unknownCommandHint(simulator, reply.message),
          simulator.drainEvents(),
        )
    }
  }

  /**
   * What the MCP App draws on the screen for an input command, so the person watching sees where
   * the agent acted: a tap or long press at `x`, `y` (where the simulator put it, for a tap by
   * label), a swipe from `x1`, `y1` to `x2`, `y2`, or the text or key sent. `label` is the short
   * caption ("tapped "Complete""). Null for every other command.
   */
  internal fun actionMark(cmd: String, args: JsonObject, result: JsonObject): JsonObject? {
    fun num(o: JsonObject, key: String) = (o[key] as? JsonPrimitive)?.doubleOrNull
    fun quoted(raw: String): String {
      val text = raw.replace(Regex("\\s+"), " ").trim()
      return "\u201c" +
        text.take(MARK_TEXT_CHARS) +
        (if (text.length > MARK_TEXT_CHARS) "\u2026" else "") +
        "\u201d"
    }
    val display = (result["display"] ?: args["display"]) as? JsonPrimitive
    return when (cmd) {
      "tap",
      "longPress" -> {
        val x = num(result, "x") ?: num(args, "x") ?: return null
        val y = num(result, "y") ?: num(args, "y") ?: return null
        val node = result["node"] as? JsonObject
        val name =
          listOf("text", "desc", "resourceId")
            .firstNotNullOfOrNull { (node?.get(it) as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() } ?: args.string("text") ?: args.string("desc")
        val verb = if (cmd == "tap") "tapped" else "long-pressed"
        buildJsonObject {
          put("kind", "tap")
          put("x", x)
          put("y", y)
          display?.let { put("display", it) }
          put("label", if (name != null) "$verb ${quoted(name)}" else verb)
        }
      }
      "swipe" -> {
        val x1 = num(args, "x1") ?: return null
        val y1 = num(args, "y1") ?: return null
        val x2 = num(args, "x2") ?: return null
        val y2 = num(args, "y2") ?: return null
        buildJsonObject {
          put("kind", "swipe")
          put("x1", x1)
          put("y1", y1)
          put("x2", x2)
          put("y2", y2)
          display?.let { put("display", it) }
          put("label", "swiped")
        }
      }
      "text" -> {
        val text = args.string("text") ?: return null
        buildJsonObject {
          put("kind", "text")
          put("label", "typed ${quoted(text)}")
        }
      }
      "key",
      "back",
      "home" -> {
        val key =
          when (cmd) {
            "back" -> "Back"
            "home" -> "Home"
            else ->
              when (val k = args["key"]) {
                is JsonArray ->
                  k.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(" ")
                is JsonPrimitive -> k.content
                else -> return null
              }
          }
        buildJsonObject {
          put("kind", "key")
          put("label", key)
        }
      }
      else -> null
    }
  }

  /**
   * For a command the simulator does not know: the commands its loaded plugins add, from the
   * `plugins` command, since a plugin the schema does not name may be what the agent wanted.
   */
  private fun unknownCommandHint(simulator: Simulator, message: String): String {
    if (!message.contains("unknown command: ")) return ""
    val plugins =
      (simulator.send(buildJsonObject { put("cmd", "plugins") }, commandTimeoutMs) as? Reply.Ok)
        ?.result
        ?.get("plugins") as? JsonArray ?: return ""
    val commands =
      plugins
        .flatMap { (it as? JsonObject)?.get("commands") as? JsonArray ?: JsonArray(emptyList()) }
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        .sorted()
    return if (commands.isEmpty()) ". No loaded plugin adds commands."
    else ". The loaded plugins add: ${commands.joinToString(", ")} (`plugins` gives their usage)."
  }

  private fun screenshot(args: JsonObject): CallToolResult {
    val simulator = simulator(args) ?: return noSimulator()
    val device = args.string("device")
    // An interactive view's own poll: which view is live goes back in `_meta` (ViewerLease).
    val activeViewer =
      args
        .string("viewer")
        ?.takeIf { it.isNotBlank() }
        ?.let { viewerLease.touch(simulator.id, it, claim = args.boolean("claim") == true) }
    // A paused view keeps its last frame: it only needs to know which view is live, so nothing is
    // captured or encoded for it, and the app's events stay for the live view and the agent.
    if (activeViewer != null && activeViewer != args.string("viewer")) {
      val paused = buildJsonObject {
        put("paused", true)
        put("activeViewer", activeViewer)
      }
      return CallToolResult(
        content = listOf(ContentBlock.Text(paused.toString())),
        structuredContent = paused,
        meta =
          simulatorResultMeta(
            simulator,
            action = "screenshot",
            running = true,
            device = device,
            activeViewer = activeViewer,
          ),
      )
    }
    val payload = buildJsonObject {
      put("cmd", "screenshot")
      args.string("path")?.let { put("path", it) }
      device?.let { put("device", it) }
      args["display"]?.let { put("display", it) }
      args.boolean("square")?.let { put("square", it) }
      args.boolean("app")?.let { put("app", it) }
      args.string("vision")?.let { put("vision", it) }
      args["radius"]?.let { put("radius", it) }
    }
    return when (val reply = simulator.send(payload, commandTimeoutMs)) {
      is Reply.Failed -> error("screenshot: ${reply.message}", simulator.drainEvents())
      is Reply.Ok -> {
        val png = reply.result.string("png")
        val summary = buildJsonObject {
          for ((key, value) in reply.result) if (key != "png") put(key, value)
          put("events", simulator.drainEvents())
        }
        CallToolResult(
          content =
            listOfNotNull(
              png?.let { ContentBlock.Image(it, "image/png") },
              ContentBlock.Text(summary.toString()),
            ),
          structuredContent = summary,
          meta =
            simulatorResultMeta(
              simulator,
              action = "screenshot",
              running = true,
              device = device,
              pngBase64 = png,
              activeViewer = activeViewer,
            ),
        )
      }
    }
  }

  /**
   * Combined watch face status + display PNG in one tool call so an agent inspects the active watch
   * face, palette colors, configurations, complication slots, pushed slots, and rendered pixels
   * together.
   */
  private fun watchfaceSnapshot(args: JsonObject): CallToolResult {
    val simulator = simulator(args) ?: return noSimulator()
    val device = args.string("device")
    val statusPayload = buildJsonObject {
      put("cmd", "watchface")
      put("op", "status")
      device?.let { put("device", it) }
    }
    val statusReply =
      when (val reply = simulator.send(statusPayload, commandTimeoutMs)) {
        is Reply.Failed ->
          return error("watchface status: ${reply.message}", simulator.drainEvents())
        is Reply.Ok -> reply.result
      }
    val shotPayload = buildJsonObject {
      put("cmd", "screenshot")
      args.string("path")?.let { put("path", it) }
      device?.let { put("device", it) }
    }
    return when (val shotReply = simulator.send(shotPayload, commandTimeoutMs)) {
      is Reply.Failed -> error("screenshot: ${shotReply.message}", simulator.drainEvents())
      is Reply.Ok -> {
        val png = shotReply.result.string("png")
        val shotMeta = buildJsonObject {
          for ((key, value) in shotReply.result) if (key != "png") put(key, value)
        }
        val summary = buildJsonObject {
          put("watchface", statusReply)
          put("screenshot", shotMeta)
          put("events", simulator.drainEvents())
        }
        CallToolResult(
          content =
            listOfNotNull(
              png?.let { ContentBlock.Image(it, "image/png") },
              ContentBlock.Text(summary.toString()),
            ),
          structuredContent = summary,
          meta =
            simulatorResultMeta(
              simulator,
              action = "watchface_snapshot",
              running = true,
              device = device,
              pngBase64 = png,
            ),
        )
      }
    }
  }

  /**
   * `reload`, after the preview build compiled the edited `files`: the CLI takes the classes
   * already on disk (`compile: false`) and skips its Gradle compile. Anything less certain reloads
   * as before, with Gradle: no `files`, `full`, a file the preview build did not compile or failed
   * to, and a fast reload that failed or found nothing changed (the app's module is not one the
   * preview build compiles). Gradle's answer then carries the compile errors, if there are any.
   */
  private fun reload(args: JsonObject): CallToolResult {
    val files =
      (args["files"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    val compiler = precompile
    if (files.isEmpty() || compiler == null || args.boolean("full") == true) {
      return replace(RELOAD, "reload", args)
    }
    if (simulator(args) == null) return noSimulator()
    val start = System.nanoTime()
    var skipped: String? =
      try {
        compiler(files)
      } catch (e: Exception) {
        "the preview build's compile threw: ${e.message ?: e}"
      }
    val precompileMs = (System.nanoTime() - start) / 1_000_000
    if (skipped == null) {
      val fast = replace(RELOAD, "reload", args, compile = false)
      val mode = fast.structuredContent?.get("mode")?.let { it as? JsonPrimitive }?.contentOrNull
      if (fast.isError != true && mode != "unchanged") {
        return fast.withPrecompile(precompileMs, skipped = null)
      }
      skipped =
        if (fast.isError == true) {
          "the reload without Gradle failed: " +
            (fast.content.firstOrNull() as? ContentBlock.Text)?.text.orEmpty().take(300)
        } else {
          "the preview build's classes changed nothing the app runs (its module is not the " +
            "app's, or the app is built from another variant)"
        }
    }
    return replace(RELOAD, "reload", args).withPrecompile(precompileMs, skipped)
  }

  private fun CallToolResult.withPrecompile(ms: Long, skipped: String?): CallToolResult {
    val structured = structuredContent ?: return this
    val merged = buildJsonObject {
      for ((key, value) in structured) put(key, value)
      put("precompiled", skipped == null)
      put("precompileMs", ms)
      skipped?.let { put("precompileSkipped", it) }
    }
    return if (isError == true) copy(structuredContent = merged)
    else copy(content = listOf(ContentBlock.Text(merged.toString())), structuredContent = merged)
  }

  /**
   * `restart` / `update`: the CLI replaces the simulator JVM and answers once the new one is ready,
   * so this waits as long as a launch may (an updated APK may convert first).
   */
  private fun replace(
    tool: String,
    cmd: String,
    args: JsonObject,
    compile: Boolean? = null,
  ): CallToolResult {
    val simulator = simulator(args) ?: return noSimulator()
    if (cmd == "update") {
      val apk = args.string("apk") ?: return error("$tool: `apk` (a path) is required.")
      if (!File(apk).absoluteFile.isFile) return error("$tool: no such APK: $apk")
    }
    val payload = buildJsonObject {
      put("cmd", cmd)
      args.string("apk")?.let { put("apk", File(it).absolutePath) }
      args.boolean("keepData")?.let { put("keepData", it) }
      args.boolean("full")?.let { put("full", it) }
      args.boolean("hotswap")?.let { put("hotswap", it) }
      args.string("device")?.let { put("device", it) }
      compile?.let { put("compile", it) }
    }
    return when (val reply = simulator.send(payload, readyTimeoutMs)) {
      is Reply.Ok -> {
        simulator.forgetAppFunctionResults(args.string("device"))
        // A new JVM, maybe a new APK: its functions are read again.
        val exposed = if (simulator.exposeAppFunctions) refreshAppFunctions(simulator) else null
        ok(
          buildJsonObject {
            for ((key, value) in reply.result) put(key, value)
            exposed?.let { put("appFunctions", it) }
            put("events", simulator.drainEvents())
          },
          simulatorResultMeta(
            simulator,
            action = cmd,
            running = true,
            device = args.string("device"),
          ),
        )
      }
      is Reply.Failed -> error("$tool: ${reply.message}", simulator.drainEvents())
    }
  }

  /**
   * `adb -s <serial> <args>` against a simulator launched with `adb`: the platform-tools `adb`
   * talks to the device the CLI serves, as it would to an emulator. Waits for the device first, as
   * an adb server started just now finds it by scanning the emulator ports.
   */
  private fun adb(args: JsonObject): CallToolResult {
    val simulator = simulator(args) ?: return noSimulator()
    val device =
      simulator.device
        ?: return error(
          "$ADB: ${simulator.id} is not an adb device: launch it with simulator_launch `adb: true`.",
        )
    val serial = device.string("serial") ?: return error("$ADB: the device has no serial.")
    val argv =
      (args["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?: args.string("command")?.let(::splitCommand)
        ?: return error(
          "$ADB: `args` (adb's arguments, e.g. [\"install\", \"/path/app.apk\"]) is required.",
        )
    val words = argv.dropWhile { it == "adb" }
    if (words.isEmpty()) return error("$ADB: no adb command given.")
    // The device is this simulator; options that pick another device or server are refused.
    val subcommand = words.firstOrNull { !it.startsWith("-") }
    (words.takeWhile { it.startsWith("-") }.firstOrNull { it in DEVICE_OPTIONS }
        ?: subcommand?.takeIf { it in OTHER_DEVICES })
      ?.let {
        return error("$ADB: `$it` reaches past this device; this tool runs against $serial only.")
      }
    // Its own limit, not the launch's: a first install converts the APK and can take longer.
    val timeout =
      (args.int("timeoutMs")?.toLong() ?: ADB_TIMEOUT_MS).coerceIn(1_000, MAX_ADB_TIMEOUT_MS)
    val wait =
      try {
        adb(listOf("-s", serial, "wait-for-device"), ADB_WAIT_MS)
      } catch (e: IllegalStateException) {
        return error("$ADB: ${e.message}")
      }
    if (wait.exitCode != 0) {
      return error(
        "$ADB: $serial did not come up in adb: ${wait.stderr.ifBlank { wait.stdoutText() }}",
      )
    }
    val run = adb(listOf("-s", serial) + words, timeout)
    val output = args.string("output")?.let { File(it).absoluteFile }
    output?.let {
      it.parentFile?.mkdirs()
      it.writeBytes(run.stdout)
    }
    val result = buildJsonObject {
      put("serial", serial)
      put("command", JsonArray((listOf("adb", "-s", serial) + words).map(::JsonPrimitive)))
      put("exitCode", run.exitCode)
      if (run.timedOut) put("timedOut", true)
      if (output != null) {
        put("output", output.path)
        put("bytes", run.stdout.size)
      } else {
        put("stdout", run.stdoutText().take(MAX_ADB_OUTPUT))
      }
      if (run.stderr.isNotBlank()) put("stderr", run.stderr.take(MAX_ADB_OUTPUT))
      put("events", simulator.drainEvents())
    }
    return if (run.exitCode == 0 && !run.timedOut) ok(result)
    else
      CallToolResult(
        content = listOf(ContentBlock.Text(result.toString())),
        structuredContent = result,
        isError = true,
      )
  }

  private fun logs(args: JsonObject): CallToolResult {
    val simulator =
      simulator(args)
        ?: args.string("simulator")?.let { id ->
          synchronized(exitedSimulators) { exitedSimulators[id] }
        }
        ?: return noSimulator()
    val device = args.string("device")
    val filter = args.string("contains")
    val count = (args.int("lines") ?: DEFAULT_LOG_LINES).coerceIn(1, STDERR_LINES)
    val lines =
      if (simulator.attached && !simulator.exited) {
        try {
          deviceLog(simulator, device, filter, count)
        } catch (e: IllegalStateException) {
          return error("simulator_logs: ${e.message}", simulator.drainEvents())
        }
      } else
        simulator
          .stderrLines()
          .filter { device == null || it.startsWith("[$device] ") || it.startsWith("[$device/") }
          .filter { filter == null || it.contains(filter) }
          .takeLast(count)
    return CallToolResult(
      content = listOf(ContentBlock.Text(lines.joinToString("\n"))),
      structuredContent =
        buildJsonObject {
          put("lines", JsonArray(lines.map(::JsonPrimitive)))
          put("events", simulator.drainEvents())
        },
      meta = simulatorResultMeta(simulator, action = "logs", running = true, device = device),
    )
  }

  /**
   * The app's log, asked of its device: a session someone else launched prints its log to them, not
   * here. Each line is as `logcat -v brief` has it, after its device's name where there are more.
   */
  private fun deviceLog(
    simulator: Simulator,
    device: String?,
    filter: String?,
    count: Int,
  ): List<String> {
    val all = simulator.deviceList()
    val targets = if (device != null) listOf(device) else all.ifEmpty { listOf(null) }
    return targets.flatMap { target ->
      val request = buildJsonObject {
        put("cmd", "logcat")
        put("op", "dump")
        // More than asked for when only some will match.
        put("tail", if (filter == null) count else STDERR_LINES)
        target?.let { put("device", it) }
      }
      when (val reply = simulator.send(request, commandTimeoutMs)) {
        is Reply.Failed -> throw IllegalStateException(reply.message)
        is Reply.Ok ->
          (reply.result["entries"] as? JsonArray)
            .orEmpty()
            .mapNotNull { it as? JsonObject }
            .map { entry ->
              (if (all.size > 1) "[$target] " else "") +
                listOfNotNull(entry.string("time"), entry.string("level")).joinToString(" ") +
                "/${entry.string("tag").orEmpty()}: ${entry.string("message").orEmpty()}"
            }
            .filter { filter == null || it.contains(filter) }
            .takeLast(count)
      }
    }
  }

  private fun stop(args: JsonObject): CallToolResult {
    val id = args.string("simulator") ?: simulators.keys.singleOrNull()
    val simulator = id?.let { simulators.remove(it) } ?: return noSimulator()
    simulator.close()
    dropAppFunctions(simulator.id)
    syncBridge()
    return ok(
      buildJsonObject {
        put("stopped", simulator.id)
        // Only this agent left: the session is whoever's it was.
        if (simulator.attached) put("sessionStillRunning", !simulator.sessionEnded)
      },
      simulatorResultMeta(simulator, action = "stop", running = false),
    )
  }

  // -----------------------------------------------------------------------------------------------
  // App Functions as tools.

  /**
   * Reads [simulator]'s App Functions (each of its apps', with `appfunctions describe`) and makes
   * them tools, telling the host when the list changed. Answers what the launch reports: the tools'
   * names, or why there are none.
   */
  private fun refreshAppFunctions(simulator: Simulator): JsonObject {
    val targets = simulator.deviceList().ifEmpty { listOf(null) }
    val entries = mutableListOf<AppFunctionTools.Entry>()
    val problems = mutableListOf<String>()
    for (device in targets) {
      val payload = buildJsonObject {
        put("cmd", "appfunctions")
        put("describe", true)
        device?.let { put("device", it) }
      }
      when (val reply = simulator.send(payload, commandTimeoutMs)) {
        is Reply.Ok -> {
          val found = AppFunctionTools.entries(simulator.id, device, reply.result)
          if (found.isNotEmpty() && reply.result.boolean("canExecute") == false) {
            problems += "${device ?: "the app"}: App Functions need API 36 (launch with sdk 36)"
          } else {
            entries += found
          }
          (reply.result["problems"] as? JsonArray)?.forEach { problem ->
            (problem as? JsonPrimitive)?.contentOrNull?.let { problems += it }
          }
        }
        is Reply.Failed -> problems += "${device ?: "the app"}: ${reply.message}"
      }
    }
    val tools =
      synchronized(appFunctionLock) {
        if (simulators[simulator.id] !== simulator) {
          // Stopped while its functions were read.
          appFunctionEntries.remove(simulator.id)
        } else {
          appFunctionEntries[simulator.id] = entries
        }
        rebuildAppFunctionTools()
      }
    return buildJsonObject {
      putJsonArray("tools") {
        tools.values
          .filter { it.entry.simulator == simulator.id }
          .forEach { tool ->
            addJsonObject {
              put("tool", tool.name)
              put("functionId", tool.entry.functionId)
              tool.entry.device?.let { put("device", it) }
            }
          }
      }
      if (entries.isEmpty() && problems.isEmpty()) {
        put("note", "The app declares no App Functions (no AppFunctionService metadata).")
      }
      if (problems.isNotEmpty()) {
        putJsonArray("problems") { problems.forEach { add(JsonPrimitive(it)) } }
      }
    }
  }

  private fun dropAppFunctions(simulatorId: String) {
    synchronized(appFunctionLock) {
      if (appFunctionEntries.remove(simulatorId) != null) rebuildAppFunctionTools()
    }
  }

  /** Under [appFunctionLock]: the tools from every simulator's entries, notifying a change. */
  private fun rebuildAppFunctionTools(): Map<String, AppFunctionTools.Tool> {
    val entries = appFunctionEntries.keys.sorted().flatMap { appFunctionEntries.getValue(it) }
    val tools = AppFunctionTools.tools(entries).associateBy { it.name }
    val changed = tools.mapValues { it.value.def } != appFunctionTools.mapValues { it.value.def }
    appFunctionTools = tools
    if (changed) {
      // The session's notification blocks on its transport: not from a tool call's own thread.
      Thread({ runCatching { onToolsChanged() } }, "mcp-app-functions-changed")
        .apply { isDaemon = true }
        .start()
    }
    return tools
  }

  /**
   * Calls an App Functions tool: `appfunctions execute` in its simulator, then, for a function that
   * answers later (androidx's run on a worker, so most), its `appFunction` event.
   */
  private suspend fun callAppFunction(
    tool: AppFunctionTools.Tool,
    args: JsonObject,
  ): CallToolResult {
    val simulator =
      simulators[tool.entry.simulator]
        ?: return error(
          "${tool.name}: simulator ${tool.entry.simulator} is no longer running; launch it again.",
        )
    simulator.beginOp()
    try {
      val command = AppFunctionTools.executeCommand(tool, args)
      val reply = withContext(Dispatchers.IO) { simulator.send(command, commandTimeoutMs) }
      val result =
        when (reply) {
          is Reply.Failed -> return error("${tool.name}: ${reply.message}")
          is Reply.Ok -> reply.result
        }
      if (result.boolean("pending") != true) return AppFunctionTools.result(tool, result)
      val requestId =
        (result["requestId"] as? JsonPrimitive)?.contentOrNull
          ?: return error("${tool.name}: the simulator gave no requestId to wait on.")
      val device = tool.entry.device
      val outcome = simulator.appFunctionResult(device, requestId, tool.entry.functionId)
      return try {
        AppFunctionTools.result(tool, withTimeout(commandTimeoutMs) { outcome.await() })
      } catch (e: TimeoutCancellationException) {
        error(
          "${tool.name}: no result within ${commandTimeoutMs / 1000}s. The function has not " +
            "called back; its answer, if it comes, is an appFunction event (simulator_command).",
        )
      } catch (e: IllegalStateException) {
        // A CancellationException is one too: the caller's cancellation goes on.
        if (e is CancellationException) throw e
        error("${tool.name}: ${e.message}")
      } finally {
        simulator.forgetAppFunctionResult(device, requestId, tool.entry.functionId)
      }
    } finally {
      simulator.endOp()
    }
  }

  /** The named simulator, or the only one running. */
  private fun simulator(args: JsonObject): Simulator? {
    val id = args.string("simulator")
    val found = if (id == null) simulators.values.singleOrNull() else simulators[id]
    found?.touch()
    return found
  }

  /** Whether the last simulator to go was one a person shared. */
  private fun leftUs(): Boolean =
    synchronized(exitedSimulators) { exitedSimulators.values.lastOrNull()?.attached == true }

  private fun noSimulator(): CallToolResult =
    error(
      if (simulators.isEmpty())
        (if (leftUs()) "The session you joined has ended, or its person stopped sharing it. "
        else "") +
          "No simulator is running: start one with simulator_launch, or join one a person has open " +
          "with simulator_attach."
      else "Name the simulator: one of ${simulators.keys.sorted().joinToString()}.",
    )

  // -----------------------------------------------------------------------------------------------

  private sealed interface Reply {
    /** [device]: the paired simulator that answered, which a command naming none goes to. */
    data class Ok(val result: JsonObject, val device: String? = null) : Reply

    data class Failed(val message: String) : Reply
  }

  /**
   * One `compose-preview launch --control stdio` (`android-simulator`) child. With [devices] (a
   * `--pair` launch) it is ready once each device has sent its `ready`, and [ready] holds each
   * one's info by device.
   */
  private class Simulator(
    val id: String,
    val apk: String,
    private val process: Process,
    val devices: Set<String> = emptySet(),
    private val expectedReadies: Int = if (devices.isEmpty()) 1 else devices.size,
    private val onExit: (Simulator) -> Unit = {},
    /** Someone else's session, which this server joined ([attach]). */
    val attached: Boolean = false,
  ) {
    val ready = CompletableFuture<JsonObject>()
    @Volatile var exited = false
    /** With [attached]: the session said it ended, rather than this server leaving it. */
    @Volatile var sessionEnded = false
    /** Whether its App Functions are tools ([refreshAppFunctions]). */
    @Volatile var exposeAppFunctions = false
    /** `appFunction` events by request id and function, for the calls waiting on them. */
    private val appFunctionResults = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()

    /**
     * Keyed by device too: each device of a paired or multi-app launch is a JVM of its own, which
     * numbers its requests from 1.
     */
    fun appFunctionResult(
      device: String?,
      requestId: String,
      function: String,
    ): CompletableFuture<JsonObject> =
      synchronized(appFunctionResults) {
        appFunctionResults.computeIfAbsent(resultKey(device, requestId, function)) {
          CompletableFuture()
        }
      }

    fun forgetAppFunctionResult(device: String?, requestId: String, function: String) {
      synchronized(appFunctionResults) {
        appFunctionResults.remove(resultKey(device, requestId, function))
      }
    }

    /**
     * The key for [device]'s result: an existing one for the same device under its other name (a
     * target named `phone` whose events say `phone/<package>`, or the reverse), else its own.
     */
    private fun resultKey(device: String?, requestId: String, function: String): String {
      val own = device.orEmpty()
      val suffix = "|$requestId|$function"
      return appFunctionResults.keys.firstOrNull { key ->
        key.endsWith(suffix) &&
          key.removeSuffix(suffix).let { other ->
            other.startsWith("$own/") || own.startsWith("$other/")
          }
      } ?: "$own$suffix"
    }

    /**
     * [device]'s JVM was replaced (every device's, with none named): it numbers its requests from 1
     * again, and a call waiting on the old one will never be answered, so it fails now. Other
     * devices' calls keep waiting.
     */
    fun forgetAppFunctionResults(device: String?) {
      val replaced = IllegalStateException("the app's simulator JVM was replaced while it ran")
      synchronized(appFunctionResults) {
        val gone =
          appFunctionResults.entries.filter { (key, _) ->
            replacedBy(key.substringBefore('|'), device)
          }
        for ((key, future) in gone) {
          appFunctionResults.remove(key)
          future.completeExceptionally(replaced)
        }
      }
    }

    private fun onAppFunctionEvent(message: JsonObject) {
      val requestId = (message["requestId"] as? JsonPrimitive)?.contentOrNull ?: return
      val function = message.string("function") ?: return
      // Results no call waits for (a command's own, answered at once) are not kept for long.
      if (appFunctionResults.size > MAX_EVENTS) {
        appFunctionResults.entries.removeIf { it.value.isDone }
      }
      // The CLI tags a multi-device launch's events with the device they came from.
      appFunctionResult(message.string("device"), requestId, function).complete(message)
    }

    @Volatile var lastUsedNanos: Long = System.nanoTime()
    private val inFlightOps = java.util.concurrent.atomic.AtomicInteger(0)

    fun touch() {
      lastUsedNanos = System.nanoTime()
    }

    fun beginOp() {
      inFlightOps.incrementAndGet()
      touch()
    }

    fun endOp() {
      touch()
      inFlightOps.decrementAndGet()
    }

    fun hasInFlightOps(): Boolean = inFlightOps.get() > 0

    /** With `adb`: the CLI's `device` event (serial, ports). */
    val deviceInfo = CompletableFuture<JsonObject>()

    val device: JsonObject?
      get() = deviceInfo.getNow(null)

    /**
     * All device targets reported by this simulator (`["phone", "watch"]` or `["phone/<package>",
     * "watch"]` for `--pair`, or the `launch` / `ready` keys for multi-app `--pair` + `--install`
     * launches).
     */
    fun deviceList(): List<String> =
      when {
        launchedApps.size > 1 -> launchedApps
        readies.size > 1 -> readies.keys.sorted()
        devices.isNotEmpty() -> devices.sorted()
        readies.isNotEmpty() -> readies.keys.sorted()
        else -> emptyList()
      }

    /** With `adb` and an APK: its `installed` or `installFailed` event. */
    val install = CompletableFuture<JsonObject>()
    @Volatile private var launchedApps: List<String> = emptyList()
    private val readies = ConcurrentHashMap<String, JsonObject>()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<Reply>>()
    private val events = ConcurrentLinkedQueue<JsonElement>()
    private val stderr = ArrayDeque<String>()
    private val stderrDone = CountDownLatch(1)
    private val requestIds = AtomicLong(1)
    private val stdin: BufferedWriter = process.outputStream.bufferedWriter()

    init {
      daemon("simulator-$id-stdout") {
        process.inputStream.bufferedReader().useLines { lines -> lines.forEach(::onLine) }
        // Its stdout closes a moment before the process is reaped: wait, so the exit is reported
        // as its code rather than "still running".
        process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)
        val exitedError = IllegalStateException("the simulator exited (${exitCode()})")
        ready.completeExceptionally(exitedError)
        install.completeExceptionally(exitedError)
        pending.values.forEach {
          it.complete(Reply.Failed("${exitedError.message}\n${stderrTail()}"))
        }
        exited = true
        onExit(this)
      }
      daemon("simulator-$id-stderr") {
        process.errorStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            synchronized(stderr) {
              stderr.addLast(line)
              while (stderr.size > STDERR_LINES) stderr.removeFirst()
            }
          }
        }
        stderrDone.countDown()
      }
    }

    private fun onLine(line: String) {
      val message = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
      val id = (message["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
      when {
        id != null -> {
          val reply =
            if ((message["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
              Reply.Ok(
                message["result"] as? JsonObject ?: JsonObject(emptyMap()),
                (message["device"] as? JsonPrimitive)?.contentOrNull,
              )
            } else {
              Reply.Failed((message["error"] as? JsonPrimitive)?.contentOrNull ?: "failed")
            }
          pending.remove(id)?.complete(reply)
        }
        message.string("event") == "launch" -> {
          onLaunch(message)
          events.add(message)
          while (events.size > MAX_EVENTS) events.poll()
        }
        message.string("event") == "ready" -> onReady(message)
        message.string("event") == "device" ->
          deviceInfo.complete(JsonObject(message.filterKeys { it != "event" }))
        message.string("event") == "installed" || message.string("event") == "installFailed" -> {
          install.complete(message)
          events.add(message)
        }
        message.containsKey("event") -> {
          if (message.string("event") == "appFunction") onAppFunctionEvent(message)
          if (message.string("event") == "ended") sessionEnded = true
          events.add(message)
          while (events.size > MAX_EVENTS) events.poll()
        }
      }
    }

    private fun onLaunch(message: JsonObject) {
      val apps =
        (message["apps"] as? JsonArray)
          ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
          .orEmpty()
      if (apps.isNotEmpty()) {
        launchedApps = apps
        maybeCompleteReady()
      }
    }

    private fun onReady(message: JsonObject) {
      val info = JsonObject(message.filterKeys { it != "event" })
      if (devices.isEmpty() && expectedReadies <= 1 && launchedApps.size <= 1) {
        ready.complete(info)
        return
      }
      val device = message.string("device") ?: return
      readies[device] = JsonObject(info.filterKeys { it != "device" })
      maybeCompleteReady()
    }

    private fun maybeCompleteReady() {
      if (ready.isDone) return
      val expected = launchedApps
      when {
        expected.size > 1 -> {
          if (readies.keys.containsAll(expected)) {
            ready.complete(JsonObject(expected.associateWith { readies.getValue(it) }))
          }
        }
        devices.isNotEmpty() -> {
          if (readies.keys.containsAll(devices)) {
            ready.complete(JsonObject(devices.associateWith { readies.getValue(it) }))
          } else if (
            readies.size >= devices.size &&
              devices.all { wanted ->
                readies.keys.any { actual -> actual == wanted || actual.startsWith("$wanted/") }
              }
          ) {
            ready.complete(JsonObject(readies.toSortedMap()))
          }
        }
        readies.size >= expectedReadies -> {
          ready.complete(JsonObject(readies.toSortedMap()))
        }
      }
    }

    fun send(command: JsonObject, timeoutMs: Long): Reply {
      if (!process.isAlive) return Reply.Failed("the simulator exited (${exitCode()})")
      val requestId = requestIds.getAndIncrement()
      val future = CompletableFuture<Reply>()
      pending[requestId] = future
      val line = JsonObject(command + ("id" to JsonPrimitive(requestId))).toString()
      try {
        synchronized(stdin) {
          stdin.write(line)
          stdin.newLine()
          stdin.flush()
        }
        return future.get(timeoutMs, TimeUnit.MILLISECONDS)
      } catch (e: TimeoutException) {
        return Reply.Failed("no reply within ${timeoutMs / 1000}s")
      } catch (e: Exception) {
        return Reply.Failed("$e\n${stderrTail()}")
      } finally {
        pending.remove(requestId)
      }
    }

    fun drainEvents(): JsonArray {
      val drained = mutableListOf<JsonElement>()
      while (true) drained += events.poll() ?: break
      return JsonArray(drained)
    }

    fun stderrLines(): List<String> = synchronized(stderr) { stderr.toList() }

    /** The last lines of stderr; once the process has exited, all of them. */
    fun stderrTail(): String {
      if (!process.isAlive) stderrDone.await(2, TimeUnit.SECONDS)
      return synchronized(stderr) { stderr.toList() }.takeLast(STDERR_REPORTED).joinToString("\n")
    }

    private fun exitCode(): String =
      if (process.isAlive) "still running" else "exit ${process.exitValue()}"

    /** Closing stdin asks the simulator to exit; anything still running after that is ended. */
    fun close() {
      runCatching { stdin.close() }
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroy() }
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
          process.descendants().forEach { it.destroyForcibly() }
          process.destroyForcibly()
        }
      }
    }

    private fun daemon(name: String, body: () -> Unit) {
      Thread(body, name).apply {
        isDaemon = true
        start()
      }
    }
  }

  // -----------------------------------------------------------------------------------------------

  private fun ok(result: JsonObject, meta: JsonObject? = null) =
    CallToolResult(
      content = listOf(ContentBlock.Text(result.toString())),
      structuredContent = result,
      meta = meta,
    )

  private fun simulatorResultMeta(
    simulator: Simulator,
    action: String,
    running: Boolean,
    device: String? = null,
    pngBase64: String? = null,
    screenshots: Map<String, String> = emptyMap(),
    mark: JsonObject? = null,
    activeViewer: String? = null,
  ): JsonObject = buildJsonObject {
    putJsonObject(RESULT_META_KEY) {
      put("simulator", simulator.id)
      activeViewer?.let { put("activeViewer", it) }
      put("apk", simulator.apk)
      put("action", action)
      put("running", running)
      val devices = simulator.deviceList()
      if (devices.isNotEmpty()) {
        putJsonArray("devices") { devices.forEach { add(JsonPrimitive(it)) } }
      }
      device?.let { put("device", it) }
      mark?.let { put("mark", it) }
      pngBase64?.let { put("pngBase64", it) }
      if (screenshots.isNotEmpty()) {
        putJsonObject("screenshots") {
          for ((dev, png) in screenshots) {
            put(dev, png)
          }
        }
      }
    }
  }

  private fun resourceMeta(): JsonObject =
    OpenAiUi.withDisplayModes(
      buildJsonObject { putJsonObject("ui") { put("prefersBorder", true) } },
    )

  /**
   * `simulator_open` carries MCP App and entrypoint metadata: `ui.resourceUri` plus
   * `com.google.antigravity/ui.entrypoints = [{type: "aux_pane"}]` for Antigravity's side pane and
   * `openai/ui.entrypoints = [{type: "global"}]` for ChatGPT / Codex.
   */
  private val openToolMeta: JsonObject by lazy {
    buildJsonObject {
      putJsonObject("ui") {
        put("resourceUri", VIEWER_URI)
        putJsonArray("visibility") {
          add(JsonPrimitive("model"))
          add(JsonPrimitive("app"))
        }
      }
      put("ui/resourceUri", VIEWER_URI)
      putJsonObject(OpenAiUi.ANTIGRAVITY_UI_KEY) {
        putJsonArray("entrypoints") {
          addJsonObject {
            put("type", "aux_pane")
            put("title", "Android Simulator")
          }
        }
      }
      putJsonObject(OpenAiUi.UI_KEY) {
        putJsonArray("entrypoints") { addJsonObject { put("type", "global") } }
      }
    }
  }

  private val openTool =
    ToolDef(
      name = OPEN,
      title = "Android simulator: open interactive view",
      icons = listOf(OpenAiUi.svgIcon(SIMULATOR_ICON_SVG)),
      meta = openToolMeta,
      description =
        "Open the interactive Android Simulator MCP App in the side pane or full view. " +
          "Shows the active simulator session (or an idle screen if none is running) and " +
          "allows tapping, swiping, typing, and inspecting. Takes no arguments (optional " +
          "`simulator` id or `device` when multiple run).",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "device":{"type":"string","description":"With a paired launch: which device's display (default phone/primary)."}
          }}
          """,
        ),
      readOnlyHint = true,
    )

  /**
   * Only `simulator_launch` links `ui.resourceUri` so MCP Apps hosts open one card per launch
   * instead of spawning duplicate cards on every follow-up command, screenshot, or log call. The
   * card is [SNAPSHOT_URI]: the launch as it was, never polled, so a chat thread of launches stays
   * light and the side pane ([OPEN], [VIEWER_URI]) is the one live view.
   */
  private val launchToolMeta: JsonObject by lazy {
    OpenAiUi.appToolMeta(
      SNAPSHOT_URI,
      entrypoints = emptyList(),
      visibility = listOf("model", "app"),
    )
  }

  private val appCallableToolMeta: JsonObject
    get() = APP_CALLABLE_TOOL_META

  private fun error(message: String, events: JsonArray? = null): CallToolResult {
    val structured =
      events?.takeIf { it.isNotEmpty() }?.let { buildJsonObject { put("events", it) } }
    return errorCallToolResult(message, structured)
  }

  private val launchTool =
    ToolDef(
      name = LAUNCH,
      title = "Android simulator: launch an APK",
      icons = listOf(OpenAiUi.svgIcon(SIMULATOR_ICON_SVG)),
      meta = launchToolMeta,
      description =
        "Run an Android APK in Robolectric's simulator (no emulator or device) and return a " +
          "simulator id plus the app's package, display size and first activity. The first " +
          "launch of an APK converts its dex (tens of seconds; cached by content after that). " +
          "The person sees the app in a window, with each tap and swipe you send drawn over " +
          "it, unless `headless`. Drive it with simulator_command and simulator_screenshot; " +
          "end it with simulator_stop. Needs Java 21+ and a local Android SDK. With `project` " +
          "(the app's Gradle build) the APK is optional, and simulator_reload delivers an " +
          "edit in seconds by compiling only the classes. With " +
          "`dataLayer: agent` the app's Wearable Data Layer is simulated and you play its " +
          "peer devices (simulator_command dataLayer). With `pair` (a Wear OS APK) a phone " +
          "and its watch run paired over a simulated Data Layer under one simulator id: " +
          "`info` then holds each device's, `device: watch` sends a command or screenshot to " +
          "the watch, every event carries its `device`, and log lines start [phone] or [watch]. " +
          "With `install` extra APKs (such as a ComplicationDataSourceService or Watch Face " +
          "Push app) run beside the main APK on the same device bus. " +
          "With `launcher` a home screen sits under the app: HOME, icons, shortcuts and the " +
          "app's own widgets (simulator_command home, widget, …); `widgets` starts with some " +
          "placed. On a Wear app `launcher` is the watch's system UI instead: watch face " +
          "(androidx WatchFaceService and Declarative / Watch Face Format faces, either via " +
          "`dwfRuntime` or built-in WFF compilation, plus Watch Face Push), launcher, " +
          "notification stream, tiles and widgets carousel, quick settings; `watchface` sets " +
          "the initial watch face APK or component, `themeFromWatchface` applies watch face " +
          "palette colors to dynamic Material 3 system colors, `tiles` starts with tiles or " +
          "Wear Widgets in the carousel, and simulator_watchface_snapshot captures watch face " +
          "status and pixels together. " +
          "With `adb` the simulator is a device adb and Android Studio see (emulator-5554 and " +
          "up), with or without an APK: drive it with simulator_adb as well.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "apk":{"type":"string","description":"Absolute path to the APK (a debug build works best). Optional with `project`, `watchface`, `formFactor`, or `adb`."},
            "project":{"type":"string","description":"The app's Gradle build (absolute path), for simulator_reload: edit, then reload without packaging an APK."},
            "module":{"type":"string","description":"With project: the app module (default app)."},
            "variant":{"type":"string","description":"With project: the variant (default debug)."},
            "live":{"type":"boolean","description":"With project: reload by itself whenever a source file is saved; each reload is a `reload` event."},
            "gradleArgs":{"type":"array","items":{"type":"string"},"description":"With project: extra Gradle arguments, e.g. --max-workers=2."},
            "standby":{"type":"boolean","description":"Keep a second simulator JVM prepared up to the app's own code, so simulator_restart and simulator_reload take seconds. Default on with project, off otherwise; it costs a second JVM's memory."},
            "headless":{"type":"boolean","description":"No window. Default false: the person can watch. A machine with no display always runs without one."},
            "showAgent":{"type":"boolean","description":"Draw your taps, swipes and commands over the window. Default true."},
            "findings":{"type":"string","description":"Opt in to runtime findings: problems the simulator notices as the app runs (crashes, main-thread stalls and I/O, touch targets, missing labels, contrast, overlapping text, round-screen clipping, system-bar and keyboard overlap, stretched layouts, recomposition loops), each naming the Android skill (`android skills add <id>`) and section that fixes it. `all`, a group (crash, app, state, perm, anr, compose, back, a11y, text, wear, e2e, adaptive) or rule ids, comma-separated. Each arrives as a `finding` event (simulator_logs); simulator_command findings {since, scan, enable, ignore, rules} lists them and changes the selection. Off by default."},
            "findingsIgnore":{"type":"string","description":"With findings: rules to leave off, as for findings (e.g. a11y.contrast)."},
            "screenReader":{"type":"boolean","description":"Start with the simulated screen reader enabled (TalkBack-style traversal, announcements, accessibility actions only)."},
            "dontKeepActivities":{"type":"boolean","description":"Developer options' Don't keep activities: each activity is destroyed as it stops and created again from its saved state when it comes back."},
            "detectLeaks":{"type":"boolean","description":"Find leaked activities as LeakCanary would, without it in the APK: a destroyed activity still reachable 5 s later is analysed with Shark and its leak trace written to logcat (LeakDetector) and sent as a `leaks` event. The `leaks` command checks and analyses on request without it."},
            "strictMode":{"type":"boolean","description":"Run the app's main thread and VM under StrictMode from launch: violations in logcat (StrictMode), as `strictMode` events and in the `strictMode` command."},
            "logNetwork":{"type":"string","enum":["basic","headers","body"],"description":"Write the app's OkHttp 5 exchanges to logcat (NetworkInspector) as HttpLoggingInterceptor does, without it in the APK. Credential headers are redacted."},
            "qualifiers":{"type":"string","description":"Display resource qualifiers, Robolectric syntax, e.g. w411dp-h891dp-xxhdpi-night. Default w360dp-h640dp-hdpi."},
            "fontScale":{"type":"string","description":"Font scale, e.g. 1.3."},
            "cutout":{"type":"string","enum":["none","punch-hole","tall","double","corner","waterfall"],"description":"The display's cutout, as the emulator's cutout overlays shape it (default none). The app sees it in its display-cutout insets; screenshots draw it black. simulator_command display {cutout} changes it later."},
            "sdk":{"type":"integer","description":"Android API level to simulate (default 37; App Functions need 36 or later)."},
            "appFunctions":{"type":"boolean","description":"Expose the app's App Functions (its AppFunctionService's functions, from androidx.appfunctions' generated metadata) as MCP tools of their own, named app_<function>, with the function's parameters and return value as their schemas. Calling one runs it as Android does for an agent. The tool list changes (tools/list_changed) as simulators start and stop. Needs sdk 36 or later, as the default is. Off unless the server runs with --app-functions."},
            "network":{"type":"string","description":"Start on wifi (default), cellular, ethernet, vpn, captive (no internet) or offline; append ,airplane (or just airplane) for airplane mode."},
            "location":{"type":"string","description":"Default startup location: a city name (e.g. London, New York, Tokyo), coordinates 'lat,lng', or 'none'. Default Mountain View (matching the Android Emulator)."},
            "networkReplay":{"type":"string","description":"Path to a HAR 1.2 recording to replay for matching OkHttp 5 requests without hitting the network."},
            "networkReplayMiss":{"type":"string","enum":["fail","pass","error"],"description":"What an unmatched request does under networkReplay: fail (default), pass, or error."},
            "fromSnapshot":{"type":"string","description":"Start from a saved snapshot: a name {\"cmd\":\"snapshot\",\"save\":…} gave for this app, or a snapshotData directory. Its data, external storage, Play services data and permissions are in place before Application.onCreate()."},
            "java":{"type":"string","description":"JDK 21+ home or java binary, when the default JDK is older."},
            "backend":{"type":"string","enum":["robolectric","apksim","aglose","adb"],"description":"What runs the app. Without it: apksim (aglose below) on Linux and Apple silicon Macs, or robolectric where apksim has no answer to the launch's arguments, and elsewhere; `backend` in `info` says which. robolectric: this simulator, with everything above. apksim (experimental): the Android CLI's `android apksim`, the real AOSP framework (API 37) on a host ART, macOS arm64 and Linux x86_64 only: starts in about a second with no dex conversion, but takes only `apk`, `headless`, `formFactor` (as its device profile) and `fresh`, has no Play services, and simulator_command maps only info, screenshot, hierarchy, find, tap, longPress, swipe, key, back, text, rotate, startActivity, broadcast, forceStop, logcat and apksim (any `android apksim` subcommand, as `args`). aglose (Linux and Apple silicon Macs): apksim, unrelated to the Android CLI's, downloaded once (about 420 MB, so the first launch is slow); takes `apk` or `project` (with `module`, `variant`, `gradleArgs` and `live`; a reload starts the app again on the built APK), `headless`, `formFactor` (phone, wear, tv), `qualifiers`, `fontScale`, `findings` and `findingsIgnore`, and refuses what it has no answer to; a command it lacks fails and says so. adb (experimental): installs and runs `apk` on a real Android that adb reaches (Waydroid, an emulator, a phone the user named); takes `serial`, `fresh` and `uninstall`; the launch result's `capabilities` list the commands it answers, and simulator_command adb {args} runs any other adb command."},
            "fresh":{"type":"boolean","description":"With backend apksim or adb: wipe the app's data first."},
            "serial":{"type":"string","description":"With backend adb: the device, as `adb devices` names it. Needed when there are several."},
            "uninstall":{"type":"boolean","description":"With backend adb: remove the app when the session ends, unless the device had it before."},
            "dataLayer":{"type":"string","enum":["agent"],"description":"Simulate the Wearable Data Layer with you as the peer: what the app sends arrives as datalayer events of kind send; simulator_command dataLayer {action} connects a peer, puts data items, sends messages and replies."},
            "fingerprint":{"type":"string","description":"Build.FINGERPRINT in place of Robolectric's 'robolectric', which some apps check to skip real work under tests."},
            "props":{"type":"array","items":{"type":"string"},"description":"With backend aglose: system properties the device starts with, each NAME=VALUE, which also set the Build fields Android reads from them, e.g. [\"ro.build.type=user\", \"ro.build.tags=release-keys\"]. Without them the device says it is a userdebug build with test-keys."},
            "pair":{"type":"string","description":"Absolute path to a Wear OS APK to run as this phone app's paired watch."},
            "pairBackend":{"type":"string","enum":["robolectric","apksim"],"description":"With pair: what runs the watch. robolectric (default): this simulator. apksim: the Android CLI's `android apksim`, paired with the phone through the Wearable Data Layer; needs experimental: true."},
            "experimental":{"type":"boolean","description":"Allow experimental features that rely on undocumented internals and may break on any update: pairBackend apksim (an apksim watch on the Data Layer). Do not rely on them."},
            "pairModule":{"type":"string","description":"With project: the Wear OS app module to build and pair as the watch (e.g. :wearApp)."},
            "pairQualifiers":{"type":"string","description":"The paired watch's display qualifiers (default a large round watch)."},
            "firebaseEmulator":{"type":"string","description":"Connect Firebase SDKs to a Firebase Local Emulator Suite: 'auth', 'auth,firestore', 'auto', 'auth=9099,...', or a firebase.json path. Without an address for Auth, an app with Firebase Auth signs in on the simulator's own Auth emulator; 'auth=none' turns that off."},
            "firebaseLive":{"type":"boolean","description":"Let the app reach the real Firebase, which is refused by default: only when the user asks, since the app then writes to its production project."},
            "firebaseProject":{"type":"string","description":"Firebase project ID override for emulator wiring (defaults to .firebaserc, the APK's project_id resource, or demo-simulator)."},
            "install":{"type":"array","items":{"type":"string"},"description":"Additional APKs to install on the same simulated device (shared DeviceBus), e.g. a complication provider or Watch Face Push app."},
            "watchface":{"type":"string","description":"Wear: initial watch face to activate on launch — an APK path, a package name, or a WatchFaceService component (pkg/.Cls). Implies launcher on Wear."},
            "dwfRuntime":{"type":"string","description":"Wear Declarative Watch Face runtime APK path, or 'auto' to use a cached/pulled DeclarativeWatchFaceRuntime.apk and fall back to built-in WFF compilation."},
            "themeFromWatchface":{"type":"boolean","description":"Wear: apply active watch face palette colors to Android dynamic Material 3 system colors (system_accent1..3, system_neutral1..2, system_primary_dark, etc.). Default true on Wear."},
            "adb":{"type":"boolean","description":"Serve the simulator to adb and Android Studio as an emulator (emulator-5554 and up): `apk` becomes optional (the device boots to its home screen or watch face), an `apk` given is installed rather than started, and simulator_adb runs adb commands against it. With `project`, the module is built once and installed (no reload or live). The result's `device` holds its serial and ports. Not with pair."},
            "formFactor":{"type":"string","enum":["phone","wear","tv","glimmer","xr","quest","car"],"description":"The device's form factor; detected from the APK when there is one. With no apk, wear boots a watch and tv boots an Android TV."},
            "playServices":{"type":"string","enum":["installed","none","outdated","disabled","invalid"],"description":"Google Play services as the app's availability checks see it: installed (default, SUCCESS), or none / outdated / disabled / invalid to test the app's error paths. simulator_command playServices {state} changes it while the app runs."},
            "wearCompanion":{"type":"string","enum":["none","pixel","samsung"],"description":"The phone's Wear OS companion app, without which a phone has no Wearable Data Layer: none (default for a phone launched alone: every Wearable call fails with API_NOT_CONNECTED, checkApiAvailability reports API_UNAVAILABLE), pixel (Pixel Watch app; default with pair or dataLayer agent) or samsung (Galaxy Wearable). Its package is installed and is what getCompanionPackageForNode names. A watch always has the Data Layer."},
            "launcher":{"type":"boolean","description":"A system UI under the app. On a phone, a home screen: HOME and Back from the app's root go there, its icons reopen the app, a long press shows the app's shortcuts, and the app's widgets are placed, sized, updated and tapped there (simulator_command home, drawer, shortcuts, shortcut, widgets, widget, picker). On a Wear app, the watch's: a watch face, launcher, notification stream, tiles and widgets carousel and quick settings (simulator_command home, launcher, notifications, notification, ongoing, tiles, watchface, health, clock, weather, accel, quickSettings)."},
            "widgets":{"type":"array","items":{"type":"string"},"description":"Widget providers (a receiver class or its short name) to place on the home screen at launch: the app starts once, then the home screen shows with them. Implies launcher."},
            "tiles":{"type":"array","items":{"type":"string"},"description":"Wear: tile or Wear Widget services (a class or its short name) in the carousel at launch. Implies launcher."},
            "displays":{"type":"array","items":{"type":"string"},"description":"Secondary displays to attach at launch, e.g. '1280x720,name=TV'."}
          }}
          """,
        ),
    )

  private val commandTool =
    ToolDef(
      name = COMMAND,
      title = "Android simulator: drive the app",
      meta = appCallableToolMeta,
      description =
        "Send one command to a running simulator and get its result plus the events the app " +
          "produced since the last call (activity resumed/destroyed, service started, intents " +
          "nothing handled, watchfaceColors). Arguments sit beside `cmd`. Commands: info; hierarchy {flat?} " +
          "(views and Compose semantics with text, desc, resourceId, bounds, flags); find " +
          "{selector}; tap {x,y | selector, index?}; longPress {… durationMs?}; swipe " +
          "{x1,y1,x2,y2,durationMs?}; key {key: BACK|ENTER|…}; back; text {text}; launch; " +
          "finish; activities; startActivity {intent}; startService/stopService/bindService/" +
          "unbindService {intent}; services; broadcast {intent}; notifications; query {uri, " +
          "projection?, selection?, args?, sort?, limit?}; components; qualifiers {value: " +
          "+land|+night|…}; appSettings {set?: {unrestrictedBattery|exactAlarms|overlay|" +
          "writeSettings|installUnknownApps|allFilesAccess|fullScreenIntent|notifications: " +
          "bool}, channels?: {<id>: none|min|low|default|high}} (the app's settings a " +
          "device's Settings changes, as the app reads them; the reply names what changed); " +
          "permissions {policy?: grant|deny|ask, grant?, deny?, answer?, " +
          "requestId?} (how the app's runtime permission requests are answered, granted by " +
          "default, as a device's permission controller does: already granted, not in the " +
          "manifest and denied twice are not asked; grant/deny name permissions and apply now " +
          "too; under ask a request waits as a permissions event {state: waiting, requestId, " +
          "ask} until answer: grant|deny|dismiss|approximate|selected or {permission: " +
          "grant|deny|dismiss}; reset), wait {ms}. adb equivalents: shell {command: " +
          "'am start -a VIEW -d <uri>' | 'pm grant <pkg> <perm>' | 'input tap x y' | " +
          "'settings put global airplane_mode_on 1' | 'content query --uri …' | 'logcat -d -s Tag' " +
          "| 'dumpsys activity' | 'wm size' | 'cmd uimode night yes' | 'run-as <pkg> ls' …} (or " +
          "args: argv) runs the matching command and returns {command, result}; structured forms: " +
          "settings {op: get|put|delete, namespace: system|secure|global, key, value?}; logcat " +
          "{op: dump|clear|follow|stop, filters? {tag: V…S}, default?, regex?, tail?} (follow " +
          "streams log events); errors {op?: list|clear, max?} lists the run's simulator, " +
          "network and app errors once each with a count; files {op: list|read|write|mkdir|delete|pull|push, path (relative " +
          "to the data dir, /data/data/<pkg>/…, /sdcard/…), to?, from?, text?, recursive?}; " +
          "content {op: query|insert|update|delete, uri, values?, selection?, args?}; network " +
          "{mode?: wifi|cellular|ethernet|vpn|captive|wear|offline, wifi?, bluetooth?, data?, airplane?, " +
          "mobile?: none|off|auto|on (a watch's LTE), wifiWhenCharging?, " +
          "metered?, cellular?: 5g|lte|3g|2g, latencyMs?, kbps?, block? [hosts], dataSaver?} " +
          "(ConnectivityManager, its callbacks and the app's real traffic: offline, connections " +
          "fail as on a device); networkSecurity {host? (a name or a list), enforce?, " +
          "userCertificates? [PEM/DER paths]} (the app's network security config, which host " +
          "gets which domain-config, the cleartext requests and TLS handshakes it refused, and " +
          "the user CAs a user trust anchor trusts); wifi {op: status|scan|connect|disconnect|request, networks? " +
          "[{ssid, rssi?, security?}], ssid?, answer?: accept|reject, policy?: accept|reject|ask} " +
          "(a WifiNetworkSpecifier request is a wifiRequest event); bluetooth {op: status|enable|" +
          "disable|request|advertise|found|remove|bond|unbond|notify|disconnect, address?, name?, " +
          "rssi?, serviceUuids?, manufacturerData? {companyId: hex}, serviceData?, gatt? " +
          "{services: [{uuid, characteristics: [{uuid, properties, value?}]}]}, characteristic?, " +
          "value? (hex or {text}), answer?, policy?} (BLE peripherals for the app's scans, a GATT " +
          "server whose writes arrive as gatt events; ACTION_REQUEST_ENABLE is a " +
          "bluetoothRequest event); display {size?: WxH|reset, density?: N|reset}; battery " +
          "{level?: 0..100, charging?, plugged?: ac|usb|wireless|none, powerSave?}; location " +
          "{place? | lat, lng, locality?, adminArea?, country?, countryCode?, postalCode?, " +
          "address?, accuracy?, altitude?, bearing?, speed?} (default Mountain View; Geocoder " +
          "resolves built-in cities and custom places offline); timezone {value}; forceStop; " +
          "clearData; kill (the app killed in the background, its state saved through a Parcel; the " +
          "next launch or startActivity re-creates the task from it); recreate (the top activity, as " +
          "Activity.recreate()); savedState (the top activity's state: bundle JSON and base64 " +
          "savedState, which launch / startActivity {savedState} take back); zoom {value?: in|out|" +
          "actual|fit|'75%'|0.75} (the simulator window's zoom, not the display: screenshots and " +
          "coordinates stay in device pixels; reports scale, sizes and screenX/screenY; errors " +
          "headless); getprop {name?}; package; packages. Wearable Data Layer (launched with " +
          "dataLayer: agent): dataLayer (state: node, peers, capabilities, data items); " +
          "dataLayer {action: connect {node?, name?, package?, capabilities?, nearby?} | " +
          "disconnect {node?} | capabilities {node?, capabilities} | put {node?, path, text|data|" +
          "dataMap, assets?} | delete {node?, path} | message {node?, path, text|data|dataMap} | " +
          "request {…} (the app's answer is a send event of type response) | reply {requestId, " +
          "text|data|dataMap|error; result for a remote activity; responseUrl for OAuth} | config " +
          "{requestTimeoutMs} | channelOpen {node?, path, channel?} (a ChannelClient channel " +
          "to the app; answers its channel token) | channelWrite {channel, text|data|dataMap} | " +
          "channelEof {channel} (ends the app's input) | channelClose {channel, errorCode?}}; " +
          "addCapability/removeCapability {name} on the app's own node. data " +
          "is base64; dataMap is JSON (string, boolean and int values bare, others " +
          "{type: long|float|double|bytes|string[]|stringList|intList|dataMapList|list, value}). " +
          "What the app sends is a " +
          "datalayer event {kind: send, type: hello|message|response|data|capabilities|activity|" +
          "oauth|channelOpen|channelData|channelEof|channelClose, to, path, requestId, token, " +
          "data, text, dataMap, assets (key: base64, as put takes them)}; channels are also " +
          "datalayer events {kind: channel, state: opened|data|inputClosed|outputClosed|closed, " +
          "channel, path}. companion {policy?: accept|reject|ask, answer?: accept|reject, " +
          "requestId?, address?, disassociate? (id)}: CompanionDeviceManager's associations (each " +
          "data-layer peer is one) and how associate() is answered; with ask, a companion event " +
          "{state: chooser, request {requestId, candidates}} waits for the answer. Screen power (Wear ambient): screen {state?: on|ambient|off, timeoutMs?, " +
          "alwaysOn?, burnIn?, lowBit?} (isInteractive, Display.getState, SCREEN_ON/OFF; an " +
          "ambient-aware app gets onEnterAmbient/onUpdateAmbient/onExitAmbient, any other app " +
          "is stopped until wake); ambient {value?, op?: update, burnIn?, lowBit?}; tilt / wake (wrist-tilt " +
          "gesture); palm / sleep; key POWER|SLEEP|WAKEUP. A touch on a sleeping screen only " +
          "wakes it. Home screen (launched with launcher): home (key HOME too; the app stops, " +
          "nothing is destroyed; returns the grid and what is on it); drawer {action?: " +
          "open|close}; shortcuts {action?: list|open, activity?}; shortcut {shortcutId}; widgets " +
          "(the app's providers with spans, resize mode, configure, preview, and the widgets " +
          "placed); widget {action: add {provider, cellX?, cellY?, spanX?, spanY?, configure?} " +
          "(runs its configure activity when it has one) | remove {widgetId} | resize " +
          "{widgetId, spanX, spanY} | update {widgetId?} (APPWIDGET_UPDATE) | reconfigure " +
          "{widgetId} | pin {answer: accept|reject} (answers the app's requestPinAppWidget)}; " +
          "picker {action?: open|close}. Home views carry sim:id/… resource ids (icon, widget, " +
          "widget_resize, drawer_icon, shortcut, picker_preview, pin_accept, …) and a widget's " +
          "own views are tappable by text. info adds surface: app|home|drawer|picker; events " +
          "home, widget {state: bound|configuring|configured|placed|updated|clicked|resized|" +
          "dataChanged|removed|pinRequested, widgetId, reason} and shortcut. Wear system UI " +
          "(a Wear app launched with launcher, tiles, or watchface): home (the watch face; key HOME too); " +
          "launcher {index? | component? | label?} (opens the app list, or launches one; key " +
          "STEM_PRIMARY too); notifications {op?: open|close|clear} (without op, every active " +
          "notification with key, channel, extras, actions, ongoingActivity, and shown: false " +
          "with hiddenBecause when a watch would drop it); notification {key, op: tap|action|" +
          "reply|dismiss|snooze, index?, text?, ms?} (any form factor; reply fills the " +
          "action's RemoteInput with text); ongoing {op?: list|tap, index?}; tiles {op: list|" +
          "add|remove|show|next|prev|refresh|layout|renderer, component?, index?, value?} (the " +
          "carousel; layout value list, tiles or pages; renderer value base or latest; tiles are " +
          "rendered by the protolayout renderer, widgets by the Remote Compose player); " +
          "watchface {op?: status|set|unset|render|config|complication|uncomplication|tap|theme|" +
          "push|pushed|removePush, component?, watchface?, slot?, type?, text?, title?, value?, " +
          "min?, max?, config?, flavor?, apk?, token?, activate?, slotId?, themeFromWatchface?, " +
          "timeMillis?, x?, y?} (hosts androidx WatchFaceService and Declarative / Watch Face " +
          "Format faces, binds local or --install cross-app ComplicationDataSourceService " +
          "providers or inline fake complications, drives user style/flavor configurations, " +
          "inspects and applies watch face palette colors, and manages Watch Face Push slots); " +
          "clock {set?, advance?, advanceMs?, time?, timeMillis?, timeZone?, is24Hour?, autoTime?, " +
          "frozen?, freeze?, rate?, reset?} (device-wide wall & monotonic clock on every form " +
          "factor; advance steps through due alarms, jobs, WorkManager, Doze windows and plugin " +
          "timers); idle {enabled?, whitelist?, maintenance?} (Doze mode); standby {bucket?} " +
          "(App Standby bucket: active|working_set|frequent|rare|restricted); health {heartRate?, " +
          "heartRateAccuracy?, steps?, stepGoal?, distanceMeters?, calories?, floors?} (feeds " +
          "watch faces, SensorManager listeners, tiles and widgets); weather {available?, " +
          "condition?, temperature?, temperatureHigh?, temperatureLow?, temperatureUnit?, " +
          "chanceOfPrecipitation?, uvIndex?, hours?, days?} (feeds WFF [WEATHER.*] expressions); " +
          "accel {x?, y?, z?} (feeds WFF gyro/tilt expressions and accelerometer listeners); " +
          "sensor {name?, values?} (virtual hardware sensors: acceleration, gyroscope, " +
          "magnetic-field, orientation, temperature, proximity, light, pressure, humidity, " +
          "heart-rate, hinge-angle); " +
          "quickSettings {airplane?, wifi?}; rotary {delta? (-1), " +
          "count? (1), intervalMs? (20)} turns the crown. System views carry sim:id/… ids " +
          "(notification_card, notification_action, notification_reply, launcher_item, " +
          "ongoing_chip, tile, widget, qs_airplane, …) with the item's identity as desc; info " +
          "adds surface: watchface|launcher|notifications|tiles|quickSettings|app, and every " +
          "app gets notification events {state: posted|updated|removed, key}. " +
          "Input and inspection: scroll {x, y, vscroll?, hscroll?} (a mouse wheel); nodeAt " +
          "{x, y} (the node drawn at a pixel); displayList {display?, reset?, path?} (a display's " +
          "frame as displaylist/1 drawing operations, its images sent once; with path, written " +
          "there); screenReader {op?: enable|disable|status|next|" +
          "previous|nextHeading|previousHeading|to|activate|longClick|customAction|scroll|nodes|" +
          "transcript|report|clearTranscript|scan, label?, switchAccess?, direction?} (simulated " +
          "screen reader and switch-access scanner); focus {op?: current|next|previous|direction|" +
          "to|activate|audit|report|clear, label?, direction?, maxSteps?} (keyboard and D-pad " +
          "focus traversal, focus traps and invisible focus); touchpad {gesture?: tap|swipe_forward|" +
          "swipe_backward|swipe_up|swipe_down | x1,y1,x2,y2 | action,x,y} (the AI glasses' touchpad); http " +
          "{record?, clear?, exchange?, har?, netlog?, replay?, replayMiss?, ignoreQueryParams?, " +
          "matchBody?, routes?, addRoute?, clearRoutes?} (the network inspector, HAR replay and " +
          "per-route fault injection); navigation {clear?} (Jetpack Navigation graphs, current " +
          "destination, back stack, fragments and visited/unvisited screen coverage); pcap " +
          "{path? | stop?, summary?} (a Wireshark capture); screenrecord {op?: start|stop|" +
          "status, path?, format?: auto|mp4|gif, fps?, display?, maxSeconds?} (records the " +
          "screen to an MP4 through the host's ffmpeg, else a GIF); capture {start?, until?: idle|" +
          "{log}|{ms}|{then}, path?, quietMs?, maxMs?, threshold?, tolerance?, semantics?, trace?} " +
          "(the frames that changed between an action and idle, with a contact sheet, both clocks, " +
          "trace sections and which nodes swapped content in place); inspector {open: network|layout} " +
          "(opens the window's tool); localization {allowList?} (audits overflows, missing " +
          "translations, hard-coded strings). Phone system UI: statusBar; navigationBar {mode?: " +
          "gesture|buttons|none}; lockScreen {op?: status|lock|unlock|pin, pin?}; keyboard {op?: " +
          "status|show|hide} (the soft keyboard); pip {op?: status|expand|close}. browser {url?, " +
          "answer?, cancel?, start?} (the pages the device's or host's browser opened); webview " +
          "{eval?, tab?} (the app's WebViews, and JavaScript in one); usb {op: status|attach|" +
          "detach|request, …}; whs {op, …} (Wear Health Services: exercises, availability, " +
          "metrics); controls {op?: list|set, panel, key, value} (the control panels' values); " +
          "systemImage (the simulated system image); telephony {phoneNumber?, callState?: " +
          "IDLE|RINGING|OFFHOOK, incomingNumber?} (TelephonyManager line 1 number and call state). " +
          "State and lifecycle: configure {state} " +
          "(applies a device state document); backup {to, transport?} (the app's backup set, as " +
          "bmgr makes it); restore {from?, transport?} (the app on a new phone, from a backup " +
          "set); peer {op?: start|stop|status, name, command} (a process playing a device); " +
          "desktop {size?} (a --desktop launch's window); hosts {allow?, deny?, forget?} " +
          "(with --desktop --host-approval: grants or refuses, for the session, the hosts the " +
          "sandboxed app asked for, each announced by a hostRequest event); quit (exits the " +
          "simulator). Bundled " +
          "plugins, each with an action or op and the arguments docs/SIMULATOR.md lists: auth " +
          "(Google sign-in and accounts), blockstore, restoreCredential (Block Store and Restore " +
          "Credentials), passkeys (Google Password Manager's passkeys), gmsLocation (fused location), gmsHome (Matter and Thread), maps, billing, " +
          "playCore (in-app updates and reviews), cast, nearby, pay, ads, scanner " +
          "(code and document scanners), referrer (install referrer), healthConnect, firebase, " +
          "splash {op?: state|show|hide} (the splash screen), glasses (AI glasses state), " +
          "xr {space?: home|full, yaw?, pitch?, distance?, focus?, head?} (Android XR Full Space " +
          "and viewpoint), wearComplications (the complication slots apps pushed to). Plugins can add more: " +
          "plugins lists each loaded plugin's id, its commands and, where it gives one, each " +
          "command's usage; send any of them as cmd with its arguments beside it. " +
          "A selector is text/desc (exact), " +
          "textContains/" +
          "descContains, resourceId (a Compose testTag when exposed), cls, clickable. An intent " +
          "is {action, data, type, package, component ('.Cls' or 'pkg/cls'), categories, " +
          "flags ([\"CLEAR_TOP\"]…), extras}. UI-changing commands answer after settleMs " +
          "(default 250) so the next screenshot shows their effect.",
      inputSchema =
        schema(
          """
          {"type":"object","required":["cmd"],"properties":{
            "simulator":{"type":"string","description":"Simulator id from simulator_launch; optional when only one runs."},
            "device":{"type":"string","description":"With a paired or multi-app (`install`) launch: which device or package runs the command (e.g. phone, watch, watch/<pkg>, or <pkg>)."},
            "cmd":{"type":"string","description":"A control-channel command. Plugins add more: `plugins` lists them, and any command it names is sent the same way.","anyOf":[{"enum":[${CONTROL_COMMANDS.joinToString(",") { "\"$it\"" }}]},{"type":"string","description":"A command a loaded plugin adds (see `plugins`)."}]},
            "text":{"type":"string"},"textContains":{"type":"string"},"desc":{"type":"string"},"descContains":{"type":"string"},
            "resourceId":{"type":"string"},"cls":{"type":"string"},"clickable":{"type":"boolean"},"index":{"type":"integer"},
            "x":{"type":"number"},"y":{"type":"number"},"z":{"type":"number"},"x1":{"type":"number"},"y1":{"type":"number"},"x2":{"type":"number"},"y2":{"type":"number"},
            "durationMs":{"type":"integer"},"steps":{"type":"integer","description":"swipe: its touch steps; health: steps today"},"stepGoal":{"type":"integer","description":"health: daily step goal (default 10000)"},"ms":{"type":"integer"},"settleMs":{"type":"integer"},"until":{"anyOf":[{"type":"string","enum":["still","idle"]},{"type":"object"},{"type":"array"},{"type":"integer"}],"description":"wait: \"still\", until the screen stops changing; capture: \"idle\", {\"ms\"}, {\"log\":{tag,message}}, {\"then\":[actions]} or a list of them"},"start":{"type":["string","object","array"],"description":"capture: the action(s) to run first, or \"now\""},"threshold":{"type":"number"},"tolerance":{"type":"integer"},"maxMs":{"type":"integer"},"pollMs":{"type":"integer"},"maxFrames":{"type":"integer"},"contactSheet":{"type":"boolean"},"semantics":{"type":"boolean"},"trace":{"type":["string","boolean"]},"quietMs":{"type":"integer","description":"wait until still: quiet window in ms (default 400)"},
            "key":{"type":["string","integer","array"]},"flat":{"type":"boolean"},"value":{"type":["string","number","boolean","object","array"]},
            "intent":{"type":"object"},"savedState":{"type":"string","description":"launch / startActivity: base64 instance state from the savedState command; a new instance is created from it."},"uri":{"type":"string"},"projection":{"type":"array","items":{"type":"string"}},
            "selection":{"type":"string"},"args":{"type":"array","items":{"type":"string"}},"sort":{"type":"string"},"limit":{"type":"integer"},
            "policy":{"type":"string","enum":["grant","deny","accept","reject","ask","succeed","cancel","auto","sheet","handoff"],"description":"permissions: grant|deny|ask; wifi/bluetooth/companion: accept|reject|ask; biometric: ask|succeed|cancel; speech/pick: ask|cancel; credentials: auto|ask|cancel; share: sheet (a phone draws the share sheet) | handoff (a share is a handoff event at once)"},"grant":{"type":"array","items":{"type":"string"}},"deny":{"type":"array","items":{"type":"string"}},"reset":{"type":"boolean"},
            "command":{"type":["string","array"],"items":{"type":"string"},"description":"shell: an adb shell command line; peer: the process to run, a list or a line run by sh -c"},
            "op":{"type":"string"},"namespace":{"type":"string","enum":["system","secure","global"]},
            "set":{"type":["object","string","integer"],"description":"appSettings: settings map; clock: ISO-8601 instant/date or epoch ms to set wall clock (ticks forward)"},
            "advance":{"type":["string","integer"],"description":"clock: ISO-8601 duration/period (P30D, PT2H, P1W) or shorthand (30d, 2h) to fast-forward time through due alarms, jobs, WorkManager and plugin timers"},
            "advanceMs":{"type":"integer","description":"clock: milliseconds to fast-forward"},
            "freeze":{"type":"boolean","description":"clock: alias for frozen"},
            "autoTime":{"type":"boolean","description":"clock: Settings.Global.AUTO_TIME toggle"},
            "enabled":{"type":"boolean","description":"idle: enable or disable Doze mode"},
            "whitelist":{"type":"boolean","description":"idle: ignore battery optimizations for the app"},
            "maintenance":{"type":"boolean","description":"idle: enter or leave a Doze maintenance window"},
            "bucket":{"type":["string","integer"],"description":"standby: App Standby bucket (active|working_set|frequent|rare|restricted)"},
            "channels":{"type":"object","description":"appSettings: a notification channel id to its importance: none|min|low|default|high"},
            "path":{"type":"string"},"to":{"type":"string"},"from":{"type":"string"},"recursive":{"type":"boolean"},
            "values":{"type":["object","array"]},"filters":{"type":"object"},"default":{"type":"string"},"regex":{"type":"string"},"tail":{"type":"integer"},
            "wifi":{"type":"boolean"},"airplane":{"type":"boolean"},"data":{"type":["boolean","string"],"description":"network: mobile data on/off; dataLayer: payload bytes, base64"},
            "mode":{"type":"string","anyOf":[{"enum":["wifi","cellular","ethernet","vpn","captive","bluetooth","wear","offline","gesture","buttons","none"]},{"type":"string"}],"description":"network: wifi|cellular|ethernet|vpn|captive|bluetooth|wear|offline (wear: a watch choosing Bluetooth through its phone, then Wi-Fi, then LTE); navigationBar: gesture|buttons|none; a plugin's own modes"},"metered":{"type":["boolean","null"]},"bluetooth":{"type":"boolean","description":"network: the Bluetooth radio"},"mobile":{"type":"string","enum":["none","off","auto","on"],"description":"network: a wear watch's LTE"},"wifiWhenCharging":{"type":"boolean"},
            "cellular":{"type":"string","enum":["5g","lte","3g","2g"]},"downKbps":{"type":"integer"},"upKbps":{"type":"integer"},
            "latencyMs":{"type":"integer"},"kbps":{"type":"integer"},"block":{"type":"array","items":{"type":"string"}},"dataSaver":{"type":"boolean"},
            "networks":{"type":"array","items":{"type":"object"}},"ssid":{"type":"string"},"bssid":{"type":"string"},"rssi":{"type":"integer"},
            "answer":{"anyOf":[{"type":"string","enum":["accept","reject","grant","deny","dismiss","approximate","selected","succeed","fail","cancel","negative","lockout","save","none"]},{"type":"string"},{"type":"integer"},{"type":"object"}]},"requestId":{"type":"integer","description":"wifi/bluetooth/permissions/companion/biometric/speech/credentials/pick request: which waiting request to answer (default the oldest); dataLayer reply: the app request it answers"},
            "enrolled":{"type":"boolean","description":"biometric: whether biometrics are enrolled"},"secure":{"type":"boolean","description":"biometric: whether device has a screen lock"},
            "cancel":{"type":"boolean","description":"speech / pick: cancel the waiting request"},"save":{"type":"object","description":"credentials: save {id, password}"},"forget":{"type":"string","description":"credentials: forget saved id"},"clear":{"type":"boolean","description":"clipboard: clear primary clip"},
            "fire":{"type":["integer","string"],"description":"alarms: index or 'next' to fire now"},"exact":{"type":"boolean","description":"alarms: grant or revoke exact alarm permission"},"run":{"type":"integer","description":"jobs: job id to start now"},
            "files":{"type":"array","items":{"type":"string"},"description":"pick: device or host file paths"},"invoke":{"type":"string","description":"assistant: App Actions capability to invoke"},"params":{"type":"object","description":"assistant / appfunctions: parameters JSON"},"execute":{"type":"string","description":"appfunctions: function id to execute"},"service":{"type":"string","description":"appfunctions: service class name"},
            "display":{"type":["integer","string"],"description":"Target display id (or 'all' for screenshot)"},"widthDp":{"type":"integer"},"heightDp":{"type":"integer"},"posture":{"type":"string"},"orientation":{"type":"string","enum":["vertical","horizontal"]},"hingeDp":{"type":"integer"},"angle":{"type":"number","description":"fold: a foldable's hinge, 0 shut to 180 open flat (value open|half|close names one)"},"qualifiers":{"type":"string"},
            "address":{"type":"string","description":"bluetooth: a device address, AA:BB:CC:DD:EE:FF"},
            "serviceUuids":{"type":"array","items":{"type":"string"}},"serviceData":{"type":"object"},"manufacturerData":{"type":"object"},
            "txPower":{"type":"integer"},"connectable":{"type":"boolean"},"gatt":{"type":"object"},"characteristic":{"type":"string"},"size":{"type":["string","object"],"description":"display: WxH|reset; desktop: {widthDp, heightDp}"},"density":{"type":["string","integer"]},
            "name":{"type":"string"},"package":{"type":"string"},"holdMs":{"type":"integer"},"longPress":{"type":"boolean"},
            "action":{"type":"string","anyOf":[{"enum":["connect","disconnect","capabilities","put","delete","message","request","reply","config","channelOpen","channelWrite","channelEof","channelClose","add","remove","resize","update","reconfigure","pin","open","close","list","change","off","down","move","up"]},{"type":"string"}],"description":"dataLayer, widget, drawer, picker, shortcuts, displays, split, touch action; and each plugin command's own actions (auth signIn, billing addProduct, …)"},
            "provider":{"type":"string","description":"widget add: the widget provider, a receiver class or its short name"},"widgetId":{"type":"integer","description":"widget: which placed widget (id is the command's own)"},
            "cellX":{"type":"integer"},"cellY":{"type":"integer"},"spanX":{"type":"integer"},"spanY":{"type":"integer"},"configure":{"type":"boolean","description":"widget add: run the configure activity even when the provider makes it optional"},
            "shortcutId":{"type":"string","description":"shortcut: which app shortcut to open"},
            "component":{"type":"string","description":"tiles / launcher / watchface: a tile, widget, activity, watch face or complication data source by class or short name"},"dataSource":{"type":"string","description":"watchface complication: alias for component"},"watchface":{"type":"string","description":"watchface complication: the watch face whose slot it fills (pkg/class); the app's own face is set if needed, any other means the demo face"},"slot":{"type":"integer","description":"watchface complication / tap: the watch face's complication slot id"},"type":{"type":["integer","string"],"description":"watchface complication / displays: ComplicationType or display type (external|virtual|rear)"},"title":{"type":"string"},"min":{"type":"number"},"max":{"type":"number"},"hasMonochromaticImage":{"type":"boolean"},"hasSmallImage":{"type":"boolean"},"config":{"type":"object","description":"watchface config: map of user style / configuration setting id to option id or boolean"},"flavor":{"type":"string","description":"watchface config: preset flavor id to apply"},"apk":{"type":"string","description":"watchface push: path to a WFF watch face APK to install into Watch Face Push"},"token":{"type":"string","description":"watchface push: validation token"},"activate":{"type":"boolean","description":"watchface push: set the pushed face active immediately"},"slotId":{"type":"string","description":"watchface push / removePush: pushed slot id"},"themeFromWatchface":{"type":"boolean","description":"watchface theme: enable or disable dynamic Material 3 system colors derived from the active watch face"},"label":{"type":"string","description":"launcher / clipboard: an app label or clip label"},
            "time":{"type":"string","description":"clock: ISO-8601 instant or HH:mm[:ss] wall clock"},"timeMillis":{"type":"integer","description":"clock / watchface render: epoch milliseconds"},"timeZone":{"type":"string","description":"clock: IANA time zone id, e.g. America/New_York"},"is24Hour":{"type":"boolean","description":"clock: 24-hour format toggle"},"frozen":{"type":"boolean","description":"clock: freeze simulated watch clock at pinned instant"},"rate":{"type":"number","description":"clock: time progression multiplier when not frozen (1.0 real-time, 60.0 one minute per second)"},"dstMode":{"type":"boolean"},
            "available":{"type":"boolean","description":"weather: whether weather data is available"},"condition":{"type":["string","integer"],"description":"weather: CLEAR_DAY, CLOUDY, FOG, HEAVY_RAIN, PARTLY_CLOUDY, RAIN, SNOW, THUNDERSTORM, WINDY, etc. (or WFF condition code 0..15)"},"temperature":{"type":"number"},"temperatureHigh":{"type":"number"},"temperatureLow":{"type":"number"},"temperatureUnit":{"type":"string","enum":["CELSIUS","FAHRENHEIT","C","F"]},"chanceOfPrecipitation":{"type":"integer"},"uvIndex":{"type":"integer"},"hours":{"type":"array","items":{"type":"object"},"description":"weather: hourly forecast entries"},"days":{"type":"array","items":{"type":"object"},"description":"weather: daily forecast entries"},
            "level":{"type":"integer","description":"battery: percentage 0..100"},"charging":{"type":"boolean","description":"battery: charging state"},"plugged":{"type":"string","enum":["ac","usb","wireless","none"]},"powerSave":{"type":"boolean"},
            "lat":{"type":"number"},"lng":{"type":"number"},"lon":{"type":"number","description":"Alias for lng"},"accuracy":{"type":"number"},"altitude":{"type":"number"},"bearing":{"type":"number"},"speed":{"type":"number"},
            "heartRate":{"type":"number"},"heartRateAccuracy":{"type":"string","enum":["unknown","no_contact","unreliable","low","medium","high"]},"distanceMeters":{"type":"number"},"calories":{"type":"number"},"floors":{"type":"number"},
            "delta":{"type":"number","description":"rotary: AXIS_SCROLL per event; negative scrolls down"},"count":{"type":"integer"},"intervalMs":{"type":"integer"},"activity":{"type":"string","description":"shortcuts: the launcher activity whose shortcuts to list or show"},
            "node":{"type":"string","description":"dataLayer: the peer node id (connect names a new one)"},"nearby":{"type":"boolean"},"capabilities":{"type":"array","items":{"type":"string"}},
            "dataMap":{"type":"object","description":"dataLayer: payload as a DataMap"},"assets":{"type":"object"},
            "channel":{"type":"string","description":"dataLayer channel*: the channel token"},"errorCode":{"type":"integer"},"disassociate":{"type":"integer","description":"companion: an association id to remove"},
            "mute":{"type":"boolean","description":"audio: mute or unmute host speaker output"},"volume":{"type":"integer","description":"audio: set STREAM_MUSIC volume (0..maxVolume)"},"record":{"type":["string","boolean","null"],"description":"audio: WAV output path to start recording, or false to stop"},
            "phoneNumber":{"type":"string","description":"telephony: device line 1 phone number"},"callState":{"type":"string","enum":["IDLE","RINGING","OFFHOOK"],"description":"telephony: simulated call state"},"incomingNumber":{"type":"string","description":"telephony: remote caller number for callState broadcasts"},
            "error":{"type":"string"},"result":{"type":"integer"},"responseUrl":{"type":"string"},"requestTimeoutMs":{"type":"integer"},
            "allowList":{"type":"array","items":{"type":"string"},"description":"localization: brand names or intentionally untranslated strings to allow"},
            "addCapability":{"type":"string"},"removeCapability":{"type":"string"},
            "state":{"anyOf":[{"type":"string","enum":["on","ambient","off","installed","none","outdated","disabled","invalid"]},{"type":"string"},{"type":"object"}],"description":"screen: on / ambient / off. playServices: installed / none / outdated / disabled / invalid. configure: a device state document (an object)."},"timeoutMs":{"type":"integer"},"alwaysOn":{"type":"boolean"},"burnIn":{"type":"boolean"},"lowBit":{"type":"boolean"},
            "switchAccess":{"type":"boolean","description":"screenReader: restrict traversal to actionable controls (switch-access scanning)"},"direction":{"type":"string","description":"screenReader scroll / focus direction: forward|backward|up|down|left|right"},"maxSteps":{"type":"integer","description":"focus: maximum Tab steps for to/audit"},"forceKey":{"type":"boolean","description":"focus activate: press Enter even on an editable text field"}
          }}
          """,
        ),
    )

  private val screenshotTool =
    ToolDef(
      name = SCREENSHOT,
      title = "Android simulator: screenshot",
      meta = appCallableToolMeta,
      description =
        "The simulator's display as a PNG image (exactly what the app draws; the window's " +
          "agent overlay is never in it). Pass `path` to also write it to disk.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "path":{"type":"string","description":"Also write the PNG here; the image is then not inlined."},
            "device":{"type":"string","description":"With a paired or multi-app launch: which device's display (default phone/primary)."},
            "display":{"type":["integer","string"],"description":"Target display id, or 'all' to write one per display."},
            "square":{"type":"boolean","description":"On a round Wear display, keep the square corners instead of cropping to the circle."},
            "app":{"type":"boolean","description":"On split screen, capture only this app's half."},
            "vision":{"type":"string","enum":["protanopia","deuteranopia","tritanopia","achromatopsia","blurred"],"description":"Show the screen as someone with this colour-vision deficiency or blurred vision sees it (only the image is filtered)."},
            "radius":{"type":"integer","description":"With vision 'blurred': the blur radius in pixels (default 2 dp)."},
            "viewer":{"type":"string","description":"The interactive view's own id, for which of several views is live. Leave out."},
            "claim":{"type":"boolean","description":"With viewer: make this view the live one. Leave out."}
          }}
          """,
        ),
      readOnlyHint = true,
    )

  private val watchfaceSnapshotTool =
    ToolDef(
      name = WATCHFACE_SNAPSHOT,
      title = "Android simulator: watch face status and screenshot",
      meta = appCallableToolMeta,
      description =
        "Capture the active Wear watch face's structured status (active face, palette colors, " +
          "themeFromWatchface, user configurations, complication slots with bounds and bound " +
          "values, pushed Watch Face Push slots) together with the current display PNG in one call.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "path":{"type":"string","description":"Also write the PNG here; the image is then not inlined."},
            "device":{"type":"string","description":"With a paired or multi-app launch: which watch device (e.g. watch)."}
          }}
          """,
        ),
      readOnlyHint = true,
    )

  private val logsTool =
    ToolDef(
      name = LOGS,
      title = "Android simulator: log",
      meta = appCallableToolMeta,
      description =
        "The latest lines the simulator logged: the app's logcat, Robolectric and stack traces. " +
          "In a paired launch each line starts [phone] or [watch]; `device` keeps one device's. " +
          "Also returns the events since the last call. In a session joined with " +
          "simulator_attach it is the app's logcat, read from the device.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "device":{"type":"string","description":"Only this device's lines, in a paired or multi-app launch."},
            "contains":{"type":"string","description":"Only lines containing this text."},
            "lines":{"type":"integer","description":"How many of the latest lines (default 100)."}
          }}
          """,
        ),
      readOnlyHint = true,
    )

  private val restartTool =
    ToolDef(
      name = RESTART,
      title = "Android simulator: restart the app",
      meta = appCallableToolMeta,
      description =
        "Start the app again in a fresh simulator JVM (a new process: statics, singletons and " +
          "in-memory state reset), without ending the simulator session. Its data (files, " +
          "databases, preferences, external storage) is kept unless keepData is false. Faster " +
          "than simulator_stop + simulator_launch: the converted classes are reused. Returns " +
          "the new `info` and timings: snapshotMs, stopMs, startMs, totalMs and startup " +
          "{jvmMs, sandboxMs, applicationMs, firstActivityMs}.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "device":{"type":"string","description":"With a paired or multi-app launch: which device restarts."},
            "keepData":{"type":"boolean","description":"Keep the app's data (default true); false starts from a clean install."}
          }}
          """,
        ),
      readOnlyHint = false,
      destructiveHint = false,
    )

  private val updateTool =
    ToolDef(
      name = UPDATE,
      title = "Android simulator: update to a rebuilt APK",
      meta = appCallableToolMeta,
      description =
        "Replace the running app with another APK, usually a rebuild of it, as `adb install " +
          "-r` would: its data is kept (keepData false drops it) and the session continues. " +
          "The APK's classes come from the CLI's conversion cache when this exact APK was seen " +
          "before; otherwise it converts first (the result's `conversion` says which, and how " +
          "long). Returns the new `info` and the same timings as simulator_restart.",
      inputSchema =
        schema(
          """
          {"type":"object","required":["apk"],"properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "apk":{"type":"string","description":"Absolute path to the new APK. Keeping data needs the same package."},
            "device":{"type":"string","description":"With a paired or multi-app launch: which device updates."},
            "keepData":{"type":"boolean","description":"Keep the app's data (default true)."}
          }}
          """,
        ),
      readOnlyHint = false,
      destructiveHint = false,
    )

  private val reloadTool =
    ToolDef(
      name = RELOAD,
      title = "Android simulator: live reload the app",
      meta = appCallableToolMeta,
      description =
        "After editing the app's source: compile it (the module's Kotlin/Java compile, which " +
          "also relinks resources; no dexing or APK packaging) and put the changed classes in " +
          "the running app. Needs a simulator_launch with `project`. An edit inside composables " +
          "only is hot-swapped (mode `hotswap`): the classes are redefined and the activity " +
          "re-created as on a rotation, so the app stays on its screen and keeps " +
          "rememberSaveable and saveable navigation state. Anything else restarts the app on " +
          "the changed classes (mode `classes`; data kept, UI state lost), and `hotswapSkipped` " +
          "says why: the first edit of a class since launch, a method or field added or " +
          "removed, a change outside a composable, a resource change, or more than one " +
          "activity. `hotswap: false` always restarts. A resource change swaps in the relinked " +
          "resources (`resources`); an asset or native-library change, or `full`, rebuilds the " +
          "APK (`apk`). A compile error is returned with the compiler's messages and the app " +
          "keeps running. Pass the edited source paths as `files`: the preview build compiles " +
          "them (as notify_file_changed does, refreshing their previews too) and the reload " +
          "skips Gradle, about a second from edit to pixels. When it cannot, it reloads through " +
          "Gradle and `precompileSkipped` says why. Returns mode " +
          "(hotswap|classes|resources|apk|unchanged), hotswapSkipped, build {ok, ms, tasks, " +
          "errors}, classesChanged, the new info, timings, and with `files` precompiled, " +
          "precompileMs and precompileSkipped.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "device":{"type":"string","description":"With a paired project launch (pairModule): which device reloads (default phone/primary, or watch)."},
            "full":{"type":"boolean","description":"Rebuild and reinstall the APK instead of overlaying classes."},
            "files":{"type":"array","items":{"type":"string"},"description":"The source files edited since the last reload (absolute paths). The preview build compiles them first, so the reload runs no Gradle."},
            "hotswap":{"type":"boolean","description":"false restarts the app even when the edit could be hot-swapped (default true)."},
            "keepData":{"type":"boolean","description":"Keep the app's data (default true)."}
          }}
          """,
        ),
      readOnlyHint = false,
      destructiveHint = false,
    )

  private val adbTool =
    ToolDef(
      name = ADB,
      title = "Android simulator: run adb against it",
      description =
        "Run an adb command against a simulator launched with `adb: true`, which serves itself " +
          "to adb as an emulator does (emulator-5554 and up): `args` is adb's arguments without " +
          "`-s`, e.g. [\"install\", \"/abs/app.apk\"], [\"shell\", \"am\", \"start\", \"-n\", " +
          "\"com.example/.Main\"], [\"shell\", \"pm list packages -3\"], [\"push\", \"/abs/f\", " +
          "\"/sdcard/f\"], [\"exec-out\", \"screencap\", \"-p\"] with `output`. An install " +
          "boots a simulator on the new APK (minutes the first time while its dex converts, " +
          "seconds after); the app is installed, not started. Wear tiles go in with " +
          "[\"shell\", \"am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es " +
          "operation add-tile --ecn component pkg/.TileService\"], as Android Studio sends " +
          "them; Studio's watch face and complication run configurations (set-watchface, " +
          "set-complication, show-watchface) work the same way. Returns exitCode, stdout (or the bytes written to `output`), stderr and the " +
          "simulator's events. Needs the SDK's platform-tools adb (ANDROID_HOME or PATH). " +
          "simulator_command and simulator_screenshot keep working on the same device.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "simulator":{"type":"string","description":"Simulator id; optional when only one runs."},
            "args":{"type":"array","items":{"type":"string"},"description":"adb's arguments, without -s (the tool adds the simulator's serial)."},
            "command":{"type":"string","description":"Instead of args: one command line, split as a shell would, e.g. \"shell getprop ro.build.version.sdk\"."},
            "output":{"type":"string","description":"Absolute path to write stdout to, as bytes, for a command whose output is data (exec-out screencap -p, exec-out run-as … cat). A pull writes to its own local path: [\"pull\", \"/sdcard/f\", \"/abs/f\"]."},
            "timeoutMs":{"type":"integer","description":"How long the command may take, at most 1800000 (default 600000: a first install converts the APK)."}
          }}
          """,
        ),
      readOnlyHint = false,
      destructiveHint = true,
    )

  /**
   * App-only (`ui.visibility = ["app"]`): the MCP App's idle screen lists these to launch with one
   * click. The model finds APKs itself, so the tool stays out of its tool list.
   */
  private val targetsTool =
    ToolDef(
      name = TARGETS,
      title = "Android simulator: APKs to launch",
      meta =
        buildJsonObject {
          putJsonObject("ui") { putJsonArray("visibility") { add(JsonPrimitive("app")) } }
        },
      description =
        "APKs the simulator view can offer to launch: ones launched before, then Gradle build " +
          "outputs (build/outputs/apk) under the client's roots, newest first. For the view; " +
          "find APKs yourself instead.",
      inputSchema = schema("""{"type":"object","properties":{}}"""),
      readOnlyHint = true,
    )

  private suspend fun targets(): CallToolResult {
    val dirs =
      roots().ifEmpty {
        listOfNotNull(
          File(".").absoluteFile.normalize().takeIf {
            it.parentFile != null && it.path != System.getProperty("user.home")
          },
        )
      }
    return ok(ApkTargets.toJson(withContext(Dispatchers.IO) { apkTargets.find(dirs) }))
  }

  private val stopTool =
    ToolDef(
      name = STOP,
      title = "Android simulator: stop it",
      meta = appCallableToolMeta,
      description =
        "End a simulator started with simulator_launch, closing its window. One joined with " +
          "simulator_attach is only left: it keeps running for whoever has it open.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{"simulator":{"type":"string","description":"Simulator id; optional when only one runs."}}}
          """,
        ),
      readOnlyHint = false,
      destructiveHint = true,
      idempotentHint = true,
    )

  private val attachTool =
    ToolDef(
      name = ATTACH,
      title = "Android simulator: join a session a person has open",
      icons = listOf(OpenAiUi.svgIcon(SIMULATOR_ICON_SVG)),
      description =
        "Join a simulator session that is already open and drive it beside the person using it, " +
          "instead of launching your own. Use it when they say \"the app I'm looking at\", " +
          "\"my session\" or give you a link. `link` is one they made on a server's page, such " +
          "as https://sim.coo.ee/agent#… (Share with an agent). Without it, joins a simulator " +
          "on this machine: in their IDE, a --desktop window, `android-simulator start`, or " +
          "another agent's; `session` names one when several run (the error lists them). Returns " +
          "a simulator id that simulator_command, simulator_screenshot and simulator_logs take. " +
          "They see where you tap. What they do comes back in `events` as " +
          "{event: input, by: person, cmd: tap, x, y}, so look at the screen again before " +
          "acting on what you saw earlier. simulator_stop leaves the session running. A link's " +
          "session allows what its server allows that person: a refused command says so.",
      inputSchema =
        schema(
          """
          {"type":"object","properties":{
            "link":{"type":"string","description":"The link the person shared: https://<server>/agent#<session>.<token>. It is a secret; do not repeat it."},
            "session":{"type":"string","description":"A session on this machine, by name or pid; optional when only one runs."},
            "name":{"type":"string","description":"What to call you on the person's screen, e.g. your own name (default Agent)."}
          }}
          """,
        ),
      readOnlyHint = false,
      destructiveHint = false,
    )

  /** One adb run: its exit code, stdout as bytes, stderr as text. */
  class AdbRun(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: String,
    val timedOut: Boolean = false,
  ) {
    fun stdoutText(): String = String(stdout, Charsets.UTF_8)
  }

  companion object {
    const val VIEWER_URI: String = "ui://compose-preview/simulator"
    /** The same page as a snapshot: `simulator_launch`'s chat card. */
    const val SNAPSHOT_URI: String = "ui://compose-preview/simulator-snapshot"
    const val MCP_APP_MIME_TYPE: String = "text/html;profile=mcp-app"
    const val RESULT_META_KEY: String = "compose-preview/simulator"
    internal const val VIEWER_ASSET: String = "simulator.html"
    internal const val DEFAULT_INITIAL_SCREENSHOT_TIMEOUT_MS: Long = 3_000L
    const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5L * 60L * 1000L

    /** `ANDROID_SIMULATOR_MCP_APP_FUNCTIONS` (or the system property) set to 1 / true. */
    internal fun defaultAppFunctions(
      raw: String? =
        System.getProperty("androidSimulator.mcp.appFunctions")
          ?: System.getenv("ANDROID_SIMULATOR_MCP_APP_FUNCTIONS"),
    ): Boolean = raw?.trim()?.lowercase() in setOf("1", "true", "yes", "on")

    internal fun defaultIdleTimeoutMs(
      raw: String? =
        System.getProperty("composeai.mcp.simulatorIdleTimeoutMs")
          ?: System.getenv("COMPOSE_PREVIEW_SIMULATOR_IDLE_TIMEOUT_MS"),
    ): Long {
      if (raw.isNullOrBlank()) return DEFAULT_IDLE_TIMEOUT_MS
      val parsed = raw.trim().toLongOrNull()
      return if (parsed != null && parsed >= 0L) parsed else DEFAULT_IDLE_TIMEOUT_MS
    }

    /**
     * Visibility-only MCP App metadata (`ui.visibility = ["model", "app"]`, no `resourceUri`):
     * keeps simulator tools app-callable without causing hosts to mount an inline card in chat.
     */
    internal val APP_CALLABLE_TOOL_META: JsonObject = buildJsonObject {
      putJsonObject("ui") {
        putJsonArray("visibility") {
          add(JsonPrimitive("model"))
          add(JsonPrimitive("app"))
        }
      }
    }

    /** A phone frame with a play indicator; monochrome 20x20 stroke icon. */
    private const val SIMULATOR_ICON_SVG: String =
      """<svg xmlns="http://www.w3.org/2000/svg" width="20" height="20" viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.33" stroke-linecap="round" stroke-linejoin="round"><rect x="5" y="2.5" width="10" height="15" rx="2"/><path d="M8.5 15h3"/><path d="M8.75 7.5v4l3.5-2z"/></svg>"""

    internal val viewerHtml: String by lazy {
      checkNotNull(SimulatorMcp::class.java.classLoader.getResourceAsStream(VIEWER_ASSET)) {
          "missing bundled Android Simulator MCP App asset: $VIEWER_ASSET"
        }
        .bufferedReader()
        .use { it.readText() }
    }

    /** [viewerHtml] marked `data-view="snapshot"`, which the page reads at start. */
    internal val snapshotHtml: String by lazy {
      val tag = "<html lang=\"en\""
      check(viewerHtml.contains(tag)) { "$VIEWER_ASSET has no `$tag` to mark as a snapshot" }
      viewerHtml.replaceFirst(tag, "$tag data-view=\"snapshot\"")
    }

    /**
     * The control-channel commands `simulator_command`'s schema names: each one the simulator (its
     * host, the CLI's supervisor, or a bundled plugin) dispatches that an agent may send. A plugin
     * that is not bundled adds its own; the schema lets any name through, and `plugins` lists them.
     * `SimulatorMcpTest` fails when the host dispatches a command that is neither here nor in
     * [INTERNAL_COMMANDS].
     */
    internal val CONTROL_COMMANDS: List<String> =
      listOf(
        "info",
        "hierarchy",
        "composition",
        "theme",
        "data",
        "find",
        "tap",
        "longPress",
        "swipe",
        "touch",
        "key",
        "back",
        "text",
        "launch",
        "finish",
        "activities",
        "startActivity",
        "startService",
        "stopService",
        "bindService",
        "unbindService",
        "services",
        "broadcast",
        "notifications",
        "query",
        "components",
        "qualifiers",
        "permissions",
        "appSettings",
        "roles",
        "sms",
        "telephony",
        "camera",
        "microphone",
        "toasts",
        "biometric",
        "speech",
        "credentials",
        "clipboard",
        "alarms",
        "jobs",
        "downloads",
        "pick",
        "share",
        "assistant",
        "appfunctions",
        "wait",
        "ping",
        "dataLayer",
        "companion",
        "shell",
        "settings",
        "logcat",
        "errors",
        "serviceStubs",
        "leaks",
        "strictMode",
        "findings",
        "localization",
        "screenReader",
        "focus",
        "privacy",
        "files",
        "content",
        "network",
        "networkSecurity",
        "wifi",
        "bluetooth",
        "audio",
        "display",
        "displays",
        "resize",
        "device",
        "rotate",
        "posture",
        "fold",
        "fontScale",
        "split",
        "foreground",
        "battery",
        "location",
        "timezone",
        "sensor",
        "forceStop",
        "clearData",
        "kill",
        "recreate",
        "savedState",
        "snapshotData",
        "getprop",
        "package",
        "packages",
        "screen",
        "ambient",
        "tilt",
        "wake",
        "palm",
        "sleep",
        "playServices",
        "home",
        "drawer",
        "shortcuts",
        "shortcut",
        "widgets",
        "widget",
        "picker",
        "launcher",
        "notification",
        "ongoing",
        "tiles",
        "watchface",
        "clock",
        "idle",
        "standby",
        "health",
        "weather",
        "accel",
        "quickSettings",
        "rotary",
        "zoom",
        "scroll",
        "nodeAt",
        "displayList",
        "touchpad",
        "keyboard",
        "statusBar",
        "navigationBar",
        "lockScreen",
        "pip",
        "browser",
        "webview",
        "usb",
        "http",
        "prefs",
        "db",
        "datastore",
        "snapshot",
        "navigation",
        "pcap",
        "screenrecord",
        "capture",
        "inspector",
        "controls",
        "plugins",
        "systemImage",
        "configure",
        "backup",
        "restore",
        "peer",
        "desktop",
        "hosts",
        "quit",
        "whs",
        "auth",
        "blockstore",
        "restoreCredential",
        "passkeys",
        "gmsLocation",
        "gmsHome",
        "maps",
        "billing",
        "playCore",
        "cast",
        "nearby",
        "pay",
        "ads",
        "scanner",
        "genai",
        "referrer",
        "healthConnect",
        "firebase",
        "splash",
        "glasses",
        "xr",
        "wearComplications",
      )

    /** Commands the host dispatches that the schema leaves out on purpose, each with why. */
    internal val INTERNAL_COMMANDS: Map<String, String> =
      mapOf(
        "screenshot" to "the simulator_screenshot tool",
        "exportData" to "the simulator service's handoff to the desktop (snapshotData, zipped)",
        "restart" to "the simulator_restart tool",
        "update" to "the simulator_update tool",
        "reload" to "the simulator_reload tool",
        "hotswap" to "simulator_reload's hot swap",
        "debugSurface" to "Android Studio's Wear surface broadcasts, as shell translates them",
        "debugApp" to "am set-debug-app, as shell translates it",
        "setprop" to "adb shell setprop, as shell translates it",
        "sysprops" to "adb shell service call activity, as shell translates it",
        "uimode" to "adb shell cmd uimode, as shell translates it",
        "deviceState" to
          "adb shell cmd device_state, as shell translates it; posture is the agent's",
        "appops" to "adb shell appops, as shell translates it",
        "accessibility" to "uiautomator dump, as shell translates it; hierarchy is the agent's",
        "instrument" to "am instrument of a helper APK, which the adb device converts and sends",
        "localSocket" to "adb forward and reverse of a local socket, on the adb device",
        "deviceProcess" to "app_process on the adb device, which converts the classes and sends it",
      )

    const val OPEN = "simulator_open"
    const val LAUNCH = "simulator_launch"
    const val ATTACH = "simulator_attach"
    const val COMMAND = "simulator_command"
    const val SCREENSHOT = "simulator_screenshot"
    const val WATCHFACE_SNAPSHOT = "simulator_watchface_snapshot"
    const val STOP = "simulator_stop"
    const val LOGS = "simulator_logs"
    const val RESTART = "simulator_restart"
    const val UPDATE = "simulator_update"
    const val RELOAD = "simulator_reload"
    const val ADB = "simulator_adb"
    const val TARGETS = "simulator_targets"

    /** How much of typed text or a tapped label a mark's caption quotes. */
    private const val MARK_TEXT_CHARS = 40
    /** The tools `tools/list` advertises, named for the CLI's `android-simulator` command. */
    val TOOL_NAMES: List<String> =
      listOf(
        OPEN,
        LAUNCH,
        ATTACH,
        COMMAND,
        SCREENSHOT,
        WATCHFACE_SNAPSHOT,
        LOGS,
        RESTART,
        UPDATE,
        RELOAD,
        ADB,
        STOP,
        TARGETS,
      )

    /**
     * Previous `android_simulator_*` names: still answered so existing host permission allowlists
     * or saved prompts keep working, while `tools/list` advertises the shorter `simulator_*` names.
     */
    val LEGACY_NAMES: Map<String, String> = TOOL_NAMES.associateBy { "android_$it" }

    /** Every name [handle] answers: [TOOL_NAMES] and their [LEGACY_NAMES]. */
    val HANDLED_NAMES: Set<String> = TOOL_NAMES.toSet() + LEGACY_NAMES.keys

    /** adb options that would point a command at another device or server. */
    private val DEVICE_OPTIONS = setOf("-s", "-t", "-d", "-e", "-H", "-P", "-L")

    /** adb commands about other devices or the server, not this one. */
    private val OTHER_DEVICES =
      setOf("connect", "disconnect", "kill-server", "start-server", "pair", "devices", "mdns")

    private const val ADB_TIMEOUT_MS = 600_000L
    private const val MAX_ADB_TIMEOUT_MS = 1_800_000L
    private const val ADB_WAIT_MS = 30_000L
    private const val DEVICE_EVENT_MS = 5_000L
    private const val MAX_ADB_OUTPUT = 64 * 1024

    /**
     * The SDK's `adb`: `ANDROID_HOME` / `ANDROID_SDK_ROOT` `platform-tools/adb`, else `adb` on
     * `PATH`.
     */
    fun defaultAdb(
      environment: Map<String, String> = System.getenv(),
    ): (List<String>, Long) -> AdbRun = { args, timeoutMs ->
      val sdkAdb =
        listOfNotNull(environment["ANDROID_HOME"], environment["ANDROID_SDK_ROOT"])
          .map { File(it, "platform-tools/adb") }
          .firstOrNull { it.canExecute() }
      val process =
        try {
          ProcessBuilder(listOf(sdkAdb?.path ?: "adb") + args).start()
        } catch (e: java.io.IOException) {
          throw IllegalStateException("no adb: set ANDROID_HOME or put platform-tools on PATH", e)
        }
      process.outputStream.close()
      val stdout = CompletableFuture.supplyAsync { process.inputStream.readBytes() }
      val stderr = CompletableFuture.supplyAsync { process.errorStream.reader().readText() }
      val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
      if (!finished) process.destroyForcibly()
      AdbRun(
        exitCode = if (finished) process.exitValue() else -1,
        stdout = runCatching { stdout.get(5, TimeUnit.SECONDS) }.getOrElse { ByteArray(0) },
        stderr = runCatching { stderr.get(5, TimeUnit.SECONDS) }.getOrElse { "" },
        timedOut = !finished,
      )
    }

    /** A command line split as `sh` splits words: quotes and backslashes, nothing else. */
    fun splitCommand(line: String): List<String> {
      val words = mutableListOf<String>()
      val word = StringBuilder()
      var inWord = false
      var quote: Char? = null
      var i = 0
      while (i < line.length) {
        val c = line[i]
        when {
          quote != null && c == quote -> quote = null
          quote == '"' && c == '\\' && i + 1 < line.length -> word.append(line[++i])
          quote != null -> word.append(c)
          c == '\'' || c == '"' -> {
            quote = c
            inWord = true
          }
          c == '\\' && i + 1 < line.length -> {
            word.append(line[++i])
            inWord = true
          }
          c.isWhitespace() -> {
            if (inWord) words += word.toString()
            word.clear()
            inWord = false
          }
          else -> {
            word.append(c)
            inWord = true
          }
        }
        i++
      }
      if (inWord) words += word.toString()
      return words
    }

    /** The devices of a paired launch, as the CLI's `device` names them. */
    private val PAIRED = setOf("phone", "watch")

    private const val STDERR_LINES = 2000
    private const val DEFAULT_LOG_LINES = 100
    private const val STDERR_REPORTED = 40
    private const val MAX_EVENTS = 200
    private const val MAX_EXITED_SIMULATORS = 8
    private const val ATTACH_TIMEOUT_MS = 90_000L
    private const val EXIT_WAIT_MS = 5_000L
    private val GRADLE_SETTINGS = listOf("settings.gradle.kts", "settings.gradle")

    /**
     * This distribution's own `android-simulator` launcher ([DesktopCommand.launcherScript]: the
     * native launcher of an installed build, else `bin/android-simulator` under the install's
     * home), else `android-simulator` on `PATH`. `ANDROID_SIMULATOR_BINARY` names another one, for
     * running the tools against a local build.
     *
     * In a build directory it runs there, and is given [AndroidSdks]' SDK as `ANDROID_HOME` when
     * neither this server's environment nor the build's `local.properties` names one, as a Gradle
     * child is.
     */
    fun defaultStarter(
      environment: Map<String, String> = System.getenv(),
      userHome: File = File(System.getProperty("user.home")),
      androidSdks: AndroidSdks = AndroidSdks(environment, userHome),
      launcher: () -> File? = { DesktopCommand.launcherScript() },
    ): (List<String>, File?) -> Process = { args, directory ->
      val binary =
        environment[BINARY_ENV]?.takeIf { it.isNotBlank() }
          ?: launcher()?.absolutePath
          ?: "android-simulator"
      ProcessBuilder(listOf(binary) + args)
        .apply {
          if (directory != null) {
            directory(directory)
            androidSdks.forBuild(directory)?.let { environment()["ANDROID_HOME"] = it.absolutePath }
          }
        }
        .start()
    }

    private val BACKENDS =
      listOf(
        LaunchTopology.ROBOLECTRIC,
        LaunchTopology.APKSIM,
        AgloseLaunch.BACKEND,
        AdbBridge.BACKEND,
      )

    /** The simulator_launch arguments `backend: apksim` takes; it refuses the others. */
    private val APKSIM_LAUNCH_ARGS = setOf("backend", "apk", "headless", "formFactor", "fresh")

    /** The simulator_launch arguments `backend: adb` takes; it refuses the others. */
    private val ADB_LAUNCH_ARGS =
      setOf("backend", "apk", "serial", "fresh", "uninstall", "headless")

    /** Names the `android-simulator` launcher the tools start, instead of this distribution's. */
    const val BINARY_ENV: String = "ANDROID_SIMULATOR_BINARY"

    private fun schema(text: String): JsonElement = Json.parseToJsonElement(text.trimIndent())

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
      (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
  }
}

/**
 * Whether an App Functions result from [other] (the name a call or event gave its device) waits on
 * the JVM a restart or update of [named] replaced: every device's with none named, else the same
 * app by any of its names (`phone`, `phone/com.example.notes`, or the package alone, an alias
 * `LaunchTopology.names` gives an app only one device has).
 */
internal fun replacedBy(other: String, named: String?): Boolean =
  named == null ||
    other == named ||
    other.startsWith("$named/") ||
    named.startsWith("$other/") ||
    other.endsWith("/$named")
