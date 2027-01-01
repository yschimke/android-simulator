package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.FlutterHostEngine
import ee.schimke.composeai.cli.HostNativesProvision
import ee.schimke.composeai.cli.simulator.aglose.AgloseBridge
import ee.schimke.composeai.cli.simulator.aglose.AgloseDesktop
import ee.schimke.composeai.cli.simulator.aglose.AgloseLaunch
import ee.schimke.composeai.cli.simulator.aglose.AglosePair
import ee.schimke.composeai.cli.simulator.aglose.AgloseScenario
import ee.schimke.composeai.cli.simulator.aglose.AgloseSnapshots
import ee.schimke.composeai.cli.simulator.browser.BrowserBroker
import ee.schimke.composeai.cli.simulator.browser.BrowserLaunch
import ee.schimke.composeai.cli.simulator.desktop.ApkLauncherInfo
import ee.schimke.composeai.cli.simulator.desktop.DeskClock
import ee.schimke.composeai.cli.simulator.desktop.DeskClockComplications
import ee.schimke.composeai.cli.simulator.desktop.DeskClockStyle
import ee.schimke.composeai.cli.simulator.desktop.DeskClockWindow
import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import ee.schimke.composeai.cli.simulator.desktop.DesktopHostApprovals
import ee.schimke.composeai.cli.simulator.desktop.DesktopInput
import ee.schimke.composeai.cli.simulator.desktop.DesktopLaunch
import ee.schimke.composeai.cli.simulator.desktop.DesktopProfile
import ee.schimke.composeai.cli.simulator.desktop.DesktopSession
import ee.schimke.composeai.cli.simulator.desktop.GlassesInput
import ee.schimke.composeai.cli.simulator.desktop.HostData
import ee.schimke.composeai.cli.simulator.desktop.OpenCommand
import ee.schimke.composeai.cli.simulator.desktop.OpenMeteo
import ee.schimke.composeai.cli.simulator.desktop.Screensaver
import ee.schimke.composeai.cli.simulator.desktop.ShellWindow
import ee.schimke.composeai.cli.simulator.desktop.StillWriter
import ee.schimke.composeai.cli.simulator.device.DeviceHost
import ee.schimke.composeai.cli.simulator.device.Jdwp
import ee.schimke.composeai.cli.simulator.device.VirtualDevice
import ee.schimke.composeai.io.composeAiCacheDir
import ee.schimke.composeai.simulator.launch.AndroidNames
import ee.schimke.composeai.simulator.launch.ApkConversionCache
import ee.schimke.composeai.simulator.launch.ApkConverter
import ee.schimke.composeai.simulator.launch.BionicLibraries
import ee.schimke.composeai.simulator.launch.DataLayerHub
import ee.schimke.composeai.simulator.launch.ElfLoader
import ee.schimke.composeai.simulator.launch.FileFacts
import ee.schimke.composeai.simulator.launch.LaunchManifest
import ee.schimke.composeai.simulator.launch.RobolectricRepository
import ee.schimke.composeai.simulator.launch.SimulatorJvm
import ee.schimke.composeai.simulator.launch.sandbox.RuntimeAssetCache
import ee.schimke.composeai.simulator.launch.sandbox.Sandbox
import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import ee.schimke.composeai.simulator.scenario.BROWSER_DEVICE
import ee.schimke.composeai.simulator.scenario.BROWSER_HOST
import ee.schimke.composeai.simulator.scenario.BROWSER_NONE
import ee.schimke.composeai.simulator.scenario.INPUT_MODE_KEYBOARD
import ee.schimke.composeai.simulator.scenario.INPUT_MODE_SCREEN_READER
import ee.schimke.composeai.simulator.scenario.INPUT_MODE_SWITCH
import ee.schimke.composeai.simulator.scenario.INPUT_MODE_TOUCH
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import ee.schimke.composeai.simulator.scenario.StoreLayout
import java.awt.GraphicsEnvironment
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * `compose-preview android-simulator <app.apk>` (and its original name, `launch`, now a trampoline
 * to it): runs an APK in Robolectric's simulator — a desktop window showing the app, driven by
 * mouse and keyboard — and, with `--control stdio`, a line-oriented JSON control channel on
 * stdin/stdout for agents and the MCP server (`docs/SIMULATOR.md`, and the feature pages at
 * preview.coo.ee/start/simulator/).
 *
 * The pieces, all cached so a second launch of the same APK starts in seconds:
 * - the APK's dex, converted to JVM classes by `:simulator-host`'s `ApkClassConverter` in its own
 *   JVM ([ApkConversionCache]);
 * - Robolectric and its native graphics runtime: the Android daemon sidecar, the same one Android
 *   previews render with;
 * - `lib-simulator/` (Robolectric's `simulator` and `:simulator-host`) and `lib-dex2jar/`, staged
 *   in the CLI distribution;
 * - `android.jar` from a local SDK, which Robolectric's configuration classes link against.
 *
 * The APK itself is Robolectric's resource APK: its compiled resources and binary manifest are read
 * as-is.
 */
class AndroidSimulatorCommand(
  /** The command line as given; [args] adds what the `--state` files' `launch` sets. */
  private val commandLine: List<String>,
  /** The verb that reached this command: `android-simulator`, or its `launch` trampoline. */
  private val invokedAs: String = NAME,
  private val environment: SimulatorHostEnvironment = SimulatorHostEnvironment.STANDALONE,
) {

  /** The `--state` files, resolved once: their sections, `launch` flags and `services`. */
  private val fixtures: StateFiles.Resolved by lazy {
    runCatching {
      StateFiles.resolve(
        scenario?.state.orEmpty() +
          commandLine.flagValuesAll("--state").map { File(it).absoluteFile },
      )
    }
      .getOrElse { fail(it.message ?: "invalid --state") }
  }

  /** The `--scenario` file, parsed once: its steps, and the fixtures and flags it starts with. */
  private val scenario: ScenarioRunner.ScenarioSpec? by lazy {
    commandLine
      .flagValue("--scenario")
      ?.let { File(it).absoluteFile }
      ?.takeIf { it.isFile }
      ?.let { file ->
        runCatching { ScenarioRecordings.scenarioFile(file) }
          .getOrElse { fail("--scenario $file: ${it.message}") }
      }
      ?.let { file ->
        runCatching { ScenarioRunner.parseScenarioFile(file) }
          .getOrElse { fail("--scenario $file: ${it.message}") }
      }
  }

  /** The matrix cell this launch runs ([ScenarioMatrix.run] starts one launch per cell). */
  private val matrixCell: ScenarioMatrix.Cell? by lazy { ScenarioMatrix.currentCell() }

  /**
   * The command line, plus the flags a matrix cell, the scenario's `launch` (and `browser`) and the
   * `--state` files' `launch` set that it doesn't, in that order of precedence.
   */
  private val args: List<String> by lazy {
    val scenarioFlags =
      scenario?.launch?.let {
        runCatching { StateFiles.launchFlags(it, "--scenario") }
          .getOrElse { e -> fail(e.message ?: "invalid --scenario launch") }
      } ?: emptyMap()
    val cellFlags = matrixCell?.let(ScenarioMatrix::flags) ?: emptyMap()
    StateFiles.withLaunchFlags(
      commandLine,
      StateFiles.layerLaunch(cellFlags, scenarioFlags, fixtures.launch),
    )
  }

  /** The `--state` files' `services`: up before the app starts, stopped when this process exits. */
  private fun startServices(reportDir: File?, verbose: Boolean) {
    if (fixtures.services.isEmpty()) return
    runCatching {
      FixtureServices.start(
        fixtures.services,
        logDir =
          reportDir?.resolve("services")
            ?: File(System.getProperty("java.io.tmpdir"), "android-simulator-services"),
        verbose = verbose,
      )
    }
      .getOrElse { fail(it.message ?: "a --state service failed to start") }
  }

  /** `--host-status-bar`: the host draws each phone's status bar ([HostStatusBar]). */
  private val hostStatusBar = "--host-status-bar" in args

  /** Each app's host-drawn bar, by its supervisor's name ("" for a lone app's). */
  private val hostBars = java.util.concurrent.ConcurrentHashMap<String, HostStatusBar>()

  /** The properties that have an app's simulator leave its bar's icons to the host. */
  private val hostBarProperties: Map<String, String>
    get() = if (hostStatusBar) mapOf("composeai.simulator.hostStatusBar" to "true") else emptyMap()

  fun run() {
    if ("--pool-stop" in args) {
      System.err.println(
        if (SimulatorPool.stop()) "compose-preview: stopped the simulator pool"
        else "compose-preview: no simulator pool is running",
      )
      exitProcess(0)
    }
    // `android-simulator dwf-runtime …`: the simulator's one setup verb, also flat as
    // `dwf-runtime`.
    if (args.firstOrNull() == "dwf-runtime") {
      DwfRuntimeCommand(args.drop(1), positionalsOf = environment.positionals).run()
      return
    }
    // `android-simulator check <apk>`: the common checks, on any APK with no configuration.
    if (commandLine.firstOrNull() == "check") {
      CheckCommand(commandLine.drop(1)).run()
      return
    }
    // `android-simulator crawl <apk>`: a sitemap of the app's screens, with no test code.
    if (commandLine.firstOrNull() == "crawl") {
      CrawlCommand(commandLine.drop(1)).run()
      return
    }
    // `android-simulator privacy <apk>`: privacy and Data Safety audit with canary egress scan.
    if (commandLine.firstOrNull() == "privacy") {
      PrivacyCommand(commandLine.drop(1)).run()
      return
    }
    // `android-simulator open <apk>`: what a file manager's "Open with" runs. A watch face opens
    // as a desk clock, anything else as a desktop app.
    if (args.firstOrNull() == "open") {
      OpenCommand(args.drop(1), environment).run()
      return
    }
    // `android-simulator bundle <app.apk> [-o app.simapp]`: the app converted ahead of time
    // (SimulatorBundle), by this launch path up to its conversion, then written out.
    if (commandLine.firstOrNull() == "bundle") {
      AndroidSimulatorCommand(bundleCommandLine(commandLine.drop(1)), invokedAs, environment).run()
      return
    }
    // `android-simulator desktop install|uninstall|list|run`: APKs as installed desktop apps.
    if (args.firstOrNull() == "desktop") {
      DesktopCommand(args.drop(1), environment).run()
      return
    }
    // `android-simulator start|cmd|events|logs|stop|sessions`: background session daemon + CLI.
    val sessionVerb = commandLine.firstOrNull()
    if (
      sessionVerb in setOf("start", "cmd", "events", "logs", "stop", "sessions", "session-daemon")
    ) {
      SimulatorSession.runVerb(sessionVerb!!, commandLine.drop(1))
      return
    }
    // `android-simulator attach`: join a session someone else launched here (LocalShare).
    if (sessionVerb == "attach") {
      AttachCommand(commandLine.drop(1)).run()
      return
    }
    if ("--help" in commandLine || "-h" in commandLine) {
      println(USAGE)
      return
    }
    findSimulatorOptionError(commandLine)?.let { error ->
      fail("$error\n\n$USAGE_SYNOPSIS\n\nRun `android-simulator --help` for all options.")
    }
    if ("--version" in commandLine || "-V" in commandLine) {
      println(cliVersion())
      return
    }
    if (AdbLaunch.asked(args)) return AdbBridge.main(args)
    AdbLaunch.misplaced(args)?.let { fail(it) }
    // What runs a scenario's app when that is apksim; without a scenario it is all of the launch.
    var aglose: List<String>? = null
    // `--desktop` on apksim has the shell around it; one that stays here says why once.
    val desktopApp = AgloseDesktop.of(args)
    when (desktopApp) {
      is AgloseDesktop.Launch.Desktop -> {
        startServices(
          args.flagValue("--report-dir")?.let { File(it).absoluteFile },
          "--verbose" in args || "-v" in args,
        )
        val exit = runCatching {
          AgloseDesktop.run(desktopApp.options)
        }
          .getOrElse { fail(it.message ?: "$it") }
        exitProcess(exit)
      }
      is AgloseDesktop.Launch.Refused -> fail(desktopApp.message)
      is AgloseDesktop.Launch.Simulator ->
        System.err.println("android-simulator: ${desktopApp.note}")
      AgloseDesktop.Launch.Other -> {}
    }
    val backend =
      if (desktopApp is AgloseDesktop.Launch.Simulator) AgloseLaunch.Simulator()
      else
        AgloseLaunch.of(
          AgloseScenario.withState(args, scenario?.state.orEmpty()),
          scenario = { scenario?.let(AgloseScenario::needsSimulator) },
        )
    when (val launch = backend) {
      is AgloseLaunch.Aglose -> {
        if (args.flagValue("--scenario") == null) {
          startServices(
            args.flagValue("--report-dir")?.let { File(it).absoluteFile },
            "--verbose" in args || "-v" in args,
          )
          return AgloseBridge.main(launch.bridgeArgs)
        }
        aglose = launch.bridgeArgs
      }
      is AgloseLaunch.Paired -> {
        startServices(
          args.flagValue("--report-dir")?.let { File(it).absoluteFile },
          "--verbose" in args || "-v" in args,
        )
        exitProcess(runCatching { AglosePair.run(launch) }.getOrElse { fail(it.message ?: "$it") })
      }
      is AgloseLaunch.Refused -> fail(launch.message)
      is AgloseLaunch.Simulator -> launch.note?.let { System.err.println("android-simulator: $it") }
    }
    if (invokedAs != NAME && "--verbose" in args) {
      System.err.println("compose-preview $invokedAs: running as `compose-preview $NAME`")
    }
    val adb = "--adb" in args
    val verbose = "--verbose" in args || "-v" in args
    val scenarioFile =
      args
        .flagValue("--scenario")
        ?.let { File(it).absoluteFile }
        ?.also { if (!it.isFile) fail("no such --scenario file: $it") }
        ?.let {
          runCatching { ScenarioRecordings.scenarioFile(it) }
            .getOrElse { e -> fail("--scenario $it: ${e.message}") }
        }
    val recordFile = args.flagValue("--record")?.let { File(it).absoluteFile }
    val reportDir =
      args.flagValue("--report-dir")?.let { File(it).absoluteFile }
        ?: scenarioFile?.let {
          File(
              System.getProperty("user.dir") ?: ".",
              "build/compose-previews/scenario/${it.nameWithoutExtension}",
            )
            .absoluteFile
        }
    if (adb && scenarioFile != null) fail("--adb and --scenario are not combined")
    if (recordFile != null && scenarioFile != null) fail("--record and --scenario are not combined")
    // A scenario's `matrix`: one launch of this CLI per cell, each with its flags and report.
    val matrix = scenario?.matrix
    if (matrix != null && matrixCell == null) {
      val cells = runCatching {
        ScenarioMatrix.cells(matrix)
      }
        .getOrElse { fail("--scenario: ${it.message}") }
      val clash =
        cells
          .flatMap { ScenarioMatrix.flags(it).keys }
          .distinct()
          .filter { flag -> commandLine.any { it == flag || it.startsWith("$flag=") } }
      if (clash.isNotEmpty()) {
        fail(
          "the scenario's matrix sets ${clash.joinToString(", ")}; drop it from the command line",
        )
      }
      exitProcess(
        ScenarioMatrix.run(cells, reportDir!!) { cell, dir ->
          ScenarioMatrix.relaunch(
            ScenarioMatrix.childArgs(commandLine, dir),
            cell,
            storeRoot = reportDir,
          )
        },
      )
    }
    // What a scenario's steps run with: the browser mode (`none` unless it or a fixture asks), and
    // a matrix cell's locale and theme before its own steps.
    val scenarioBrowser =
      browserMode(args.flagValue("--browser"), desktop = false, unattended = true)
    val scenarioInputMode =
      when (val mode = args.flagValue("--input-mode")?.lowercase() ?: INPUT_MODE_TOUCH) {
        INPUT_MODE_TOUCH,
        INPUT_MODE_SCREEN_READER,
        INPUT_MODE_KEYBOARD,
        INPUT_MODE_SWITCH -> mode
        else ->
          fail(
            "--input-mode must be touch, screen-reader, keyboard, or switch (got '$mode')",
          )
      }
    val scenarioPrologue = matrixCell?.let(ScenarioMatrix::prologue).orEmpty()
    val scenarioStoreLocale =
      matrixCell?.values?.get("locale") ?: args.flagValue("--store-locale") ?: "en-US"
    val scenarioStoreDevice =
      args.flagValue("--store-device")
        ?: matrixCell?.values?.get("device")
        ?: args.flagValue("--device")
        ?: args.flagValue("--form-factor")
    val scenarioStoreOutBase = ScenarioMatrix.storeRoot() ?: reportDir
    val scenarioStoreLayout =
      args.flagValue("--store-layout")?.let { raw ->
        runCatching { StoreLayout.parse(raw) }
          .getOrElse { fail(it.message ?: "bad --store-layout") }
      }
    val scenarioStoreOut = args.flagValue("--store-out")?.let(::File)
    val updateGoldens = "--update-goldens" in args
    val scenarioStoreClean =
      when {
        "--store-clean" in args -> true
        "--no-store-clean" in args -> false
        else -> null
      }
    if (aglose != null) {
      startServices(reportDir, verbose)
      exitProcess(
        ScenarioRunner.runWithPairedSession(
          scenarioFile = scenarioFile!!,
          reportDir = reportDir!!,
          verbose = verbose,
          browserMode = scenarioBrowser,
          inputMode = scenarioInputMode,
          prologue = scenarioPrologue,
          storeLocale = scenarioStoreLocale,
          storeDevice = scenarioStoreDevice,
          storeOutBase = scenarioStoreOutBase,
          storeLayoutOverride = scenarioStoreLayout,
          storeOutOverride = scenarioStoreOut,
          storeCleanOverride = scenarioStoreClean,
          updateGoldens = updateGoldens,
          goldenCell = matrixCell?.name,
        ) { input, output ->
          AgloseScenario.run(
            ScenarioMatrix.command(listOf("aglose-bridge") + aglose),
            input,
            output,
          )
        },
      )
    }
    // `--project <dir> --android-test`: the module's androidTest suite from what the compiler
    // wrote, over APKs converted once (ProjectTests). Built and compiled here, before anything
    // below needs the APKs.
    val androidTest = "--android-test" in args
    if (androidTest) {
      if (args.flagValue("--project") == null) {
        fail("--android-test runs a --project's androidTest suite: add --project <dir>")
      }
      if (args.flagValue("--instrument") != null) {
        fail("--android-test builds and compiles the test APK itself; drop --instrument")
      }
      if (environment.firstPositional(args) != null) {
        fail("--android-test runs the --project's own app; drop the APK")
      }
    }
    val projectTests =
      if (androidTest) {
        projectTests().run {
          val prepared =
            try {
              prepare()
            } finally {
              close()
            }
          if (prepared == null) {
            writeInstrumentError(
              args.flagValue("--test-json"),
              "the project's build failed; its errors are above",
            )
            fail("--android-test: the build failed")
          }
          this to prepared
        }
      } else null
    val projectRun = projectTests?.second
    projectRun?.let { run ->
      System.err.println(
        "compose-preview android-simulator: --android-test: " +
          (run.built?.let { "built the APKs ($it)" }
            ?: "${run.appChanged.size} app and ${run.testChanged.size} test class(es) " +
              "compiled since the base") +
          " in ${run.buildMs} ms",
      )
    }
    // `--instrument <test.apk>`: the instrumentation APK's tests, in the app's simulator, then
    // exit.
    val instrumentApk =
      args
        .flagValue("--instrument")
        ?.let { File(it).absoluteFile }
        ?.also { if (!it.isFile) fail("no such --instrument APK: $it") } ?: projectRun?.testApk
    if (instrumentApk != null) {
      val clash =
        listOfNotNull(
            "--control",
            "--scenario",
            "--adb",
            "--project".takeIf { !androidTest },
            "--live",
            "--pair",
            "--install",
            "--app",
            "--home",
            "--apps",
          )
          .filter { flag -> args.any { it == flag } }
      if (clash.isNotEmpty()) {
        fail("--instrument runs one app's tests and exits; drop ${clash.joinToString(", ")}")
      }
    }
    val shards =
      args.flagValue("--shards")?.let {
        it.toIntOrNull()?.takeIf { n -> n in 1..MAX_SHARDS }
          ?: fail("--shards takes a count from 1 to $MAX_SHARDS")
      } ?: 1
    if (shards > 1 && instrumentApk == null) fail("--shards splits an --instrument run; add one")
    // `--pool`: the run takes a simulator the pool started ahead of it (SimulatorPool).
    val pool = "--pool" in args || System.getenv(POOL_ENV) == "1"
    if ("--pool" in args && instrumentApk == null) fail("--pool runs --instrument tests; add one")
    // `--desktop`: the app as a desktop app. The simulator runs headless and this process is the
    // shell around it (DesktopSession): its window, and what the app asks of the host. The shell
    // drives the simulator's control channel as an agent would, with or without one beside it.
    // `--desk-clock`: a watch face alone on the desk (DeskClock), the same shell with a round
    // window
    // of its own; `--screensaver` full screen, `--still <png>` no window at all.
    val deskClock = "--desk-clock" in args || "--screensaver" in args || "--still" in args
    val stillFile = args.flagValue("--still")?.let { File(it).absoluteFile }
    val desktop = "--desktop" in args || deskClock
    val agentControl = args.flagValue("--control") ?: if (scenarioFile != null) "stdio" else null
    if (agentControl != null && agentControl != "stdio") fail("--control supports only `stdio`")
    // `--browser host`: the host's Chromium is the app's browser (BrowserBroker), driven from this
    // process over the simulator's channel, agent or not. A one-app `--scenario` takes it too.
    val browserHost = args.flagValue("--browser") == BROWSER_HOST
    if (browserHost) {
      val clash =
        listOf("--adb", "--pair", "--install", "--app", "--apps", "--instrument").filter {
          it in args
        }
      if (clash.isNotEmpty()) {
        fail("--browser host serves one app's launch; drop ${clash.joinToString(", ")}")
      }
    }
    val control = agentControl ?: if (desktop) "desktop" else if (browserHost) "browser" else null
    if (desktop) {
      val clash =
        listOf(
            "--adb",
            "--scenario",
            "--pair",
            "--install",
            "--app",
            "--instrument",
            "--headless",
            "--project",
            "--display",
          )
          .filter { it in args }
      if (clash.isNotEmpty()) {
        fail("--desktop runs one app in a window of its own; drop ${clash.joinToString(", ")}")
      }
      if (stillFile == null && GraphicsEnvironment.isHeadless()) {
        fail(
          "--desktop needs a display for its window; there is none here" +
            if (deskClock) " (--still <png> writes the face without one)" else "",
        )
      }
      args.flagValue("--links")?.let {
        if (it !in DesktopLaunch.LINK_POLICIES) {
          fail("--links is ${DesktopLaunch.LINK_POLICIES.joinToString(", ")}, not $it")
        }
      }
    }
    args.flagValue("--browser")?.let {
      if (it !in BROWSER_MODES) fail("--browser is ${BROWSER_MODES.joinToString(", ")}, not $it")
    }
    args.flagValue("--webview")?.let {
      if (it !in WEBVIEW_MODES) fail("--webview is ${WEBVIEW_MODES.joinToString(", ")}, not $it")
    }
    args.flagValue("--cutout")?.let {
      if (it !in CUTOUT_SHAPES) fail("--cutout is ${CUTOUT_SHAPES.joinToString(", ")}, not $it")
    }
    args.flagValue("--audio")?.let {
      if (it !in AUDIO_MODES) fail("--audio is ${AUDIO_MODES.joinToString(", ")}, not $it")
    }
    args.flagValue("--asset-links")?.let {
      if (it !in ASSET_LINKS_MODES) {
        fail("--asset-links is ${ASSET_LINKS_MODES.joinToString(", ")}, not $it")
      }
    }
    args.flagValue("--map-tiles")?.let {
      if (!validMapTiles(it)) fail("--map-tiles is osm, none or a URL with {z}/{x}/{y}, not $it")
    }
    // The desktop app's sandbox (phase 2 of design/SIMULATOR_DESKTOP.md): the simulator JVM and the
    // APK's converter see the system's software, their own jars and caches, the shell's shared
    // directory and the app's profile, and nothing else of this machine; the app's network is the
    // shell's proxy. `auto` falls back to none, with a warning, where bubblewrap cannot run.
    val sandboxMode =
      if ("--no-sandbox" in args) "none"
      else args.flagValue("--sandbox") ?: if (desktop) "auto" else "none"
    val sandboxNetwork = args.flagValue("--sandbox-network") ?: "proxy"
    val allowHosts = args.flagValuesAll("--allow-host").map { it.lowercase() }.toSet()
    // Ports of the host's own loopback the sandboxed app may reach, as 10.0.2.2.
    val allowHostPorts =
      args
        .flagValue("--allow-host-ports")
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.map {
          it.toIntOrNull()?.takeIf { port -> port in 1..65535 }
            ?: fail("--allow-host-ports takes ports, e.g. 8080,9099; not $it")
        }
        ?.toSet() ?: emptySet()
    if (!desktop && (sandboxMode != "none" || args.flagValue("--sandbox-network") != null)) {
      fail("--sandbox and --sandbox-network sandbox a --desktop app; add --desktop")
    }
    if (sandboxNetwork !in SANDBOX_NETWORKS) {
      fail("--sandbox-network is ${SANDBOX_NETWORKS.joinToString(", ")}, not $sandboxNetwork")
    }
    val sandbox = runCatching {
      Sandbox.choose(sandboxMode)
    }
      .getOrElse { fail(it.message ?: "$it") }
      .also { choice ->
        choice.warning?.let { System.err.println("compose-preview android-simulator: $it") }
      }
      .sandbox
    val sandboxed = sandbox !is Sandbox.None
    if (sandboxed && debugOptions(args) != null) {
      fail(
        "--debug needs the simulator JVM's debugger port on this machine's loopback, which the " +
          "--desktop sandbox does not open; add --no-sandbox to debug a desktop app",
      )
    }
    if (allowHostPorts.isNotEmpty() && (!sandboxed || sandboxNetwork != "proxy")) {
      fail(
        "--allow-host-ports opens host ports to a sandboxed app through its proxy; it needs the " +
          "sandbox and --sandbox-network proxy",
      )
    }
    val fakeServicesProperties =
      args.flagValue("--fake-services")?.let { raw ->
        val sets = raw.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        sets
          .firstOrNull { it !in FAKE_SERVICE_SETS }
          ?.let { fail("unknown --fake-services $it (${FAKE_SERVICE_SETS.joinToString(", ")})") }
        if (sets.isEmpty()) emptyMap() else mapOf(FAKE_SERVICES_PROPERTY to sets.joinToString(","))
      } ?: emptyMap()
    val userCaFiles = args.flagValuesAll("--user-ca").map { File(it).absoluteFile }
    userCaFiles.firstOrNull { !it.isFile }?.let { fail("no such --user-ca file: ${it.path}") }
    val userCaProperties =
      if (userCaFiles.isEmpty()) emptyMap()
      else mapOf(USER_CA_PROPERTY to userCaFiles.joinToString(File.pathSeparator) { it.path })
    val httpProxyProperties = runCatching {
      SimulatorJvm.httpProxyProperties(
        args.flagValue("--http-proxy"),
        args.flagValuesAll("--proxy-ca").map { File(it).absoluteFile },
      )
    }
      .getOrElse { fail(it.message ?: "invalid --http-proxy") }
    if (
      SimulatorJvm.PROPERTY_HTTP_PROXY in httpProxyProperties &&
        sandboxed &&
        sandboxNetwork != "host"
    ) {
      fail(
        "--http-proxy sends the app's traffic straight to your proxy; a sandboxed app reaches the " +
          "network only through the shell's. Add --sandbox-network host, or --no-sandbox",
      )
    }
    if (allowHosts.isNotEmpty() && (!sandboxed || sandboxNetwork != "proxy")) {
      fail(
        "--allow-host lists the hosts a sandboxed app's proxy lets through; it needs the sandbox and --sandbox-network proxy",
      )
    }
    // `--host-approval ask|agent`: a host off --allow-host waits for the person's or the agent's
    // answer (DesktopHostApprovals) instead of being refused; with no --allow-host, none is open
    // unasked.
    val hostApproval = args.flagValue("--host-approval")
    if (hostApproval != null) {
      if (hostApproval !in DesktopHostApprovals.MODES) {
        fail(
          "--host-approval is ${DesktopHostApprovals.MODES.joinToString(" or ")}, not $hostApproval",
        )
      }
      if (!sandboxed || sandboxNetwork != "proxy") {
        fail(
          "--host-approval decides the hosts a sandboxed app's proxy lets through; it needs the " +
            "sandbox and --sandbox-network proxy",
        )
      }
      if (hostApproval == DesktopHostApprovals.AGENT && agentControl == null) {
        fail("--host-approval agent asks the agent on the control channel; add --control stdio")
      }
      if (hostApproval == DesktopHostApprovals.ASK && GraphicsEnvironment.isHeadless()) {
        fail("--host-approval ask asks in a dialog, and there is no display; use agent")
      }
    }
    /** [command] in the sandbox, reading what it names and writing only [write]. */
    fun sandboxed(
      command: List<String>,
      write: Set<File>,
      network: SandboxPolicy.Network = SandboxPolicy.Network.NONE,
      home: File? = write.firstOrNull(),
      read: Set<File> = emptySet(),
      readAt: Map<File, File> = emptyMap(),
      loopbackPorts: Set<Int> = emptySet(),
    ): List<String> =
      if (!sandboxed) command
      else
        sandbox.wrap(
          command,
          SandboxPolicy(
              read = read,
              write = write,
              network = network,
              home = home,
              readAt = readAt,
              loopbackPorts = loopbackPorts,
            )
            .withPathsOf(command, System.getenv()),
        )
    // With --adb, --project builds the app once and installs it on the device, as Android Studio's
    // Run does; there is no supervised simulator to reload, so --live has nothing to drive.
    if (adb && "--live" in args) {
      fail(
        "--live reloads a supervised simulator; --adb installs the --project build once: drop --live",
      )
    }
    val pairModule = args.flagValue("--pair-module")
    if (pairModule != null) {
      if (args.flagValue("--project") == null) {
        fail("--pair-module builds the paired watch app from --project: add --project <dir>")
      }
      if (args.flagValue("--pair") != null) {
        fail("--pair-module and --pair both pick the paired watch app; drop one")
      }
      if (androidTest) fail("--android-test runs one module's tests; drop --pair-module")
      if (adb) fail("--adb runs one device; drop --pair-module")
    }
    val live = liveReload()
    val pairLive = pairModule?.let { liveReload(it) }
    val liveWatch = "--live" in args
    // A warm JVM waiting for the next restart: worth its memory when restarts are the loop.
    val standby =
      !adb &&
        scenarioFile == null &&
        "--no-standby" !in args &&
        ("--standby" in args || live != null)
    if (liveWatch && live == null) fail("--live needs --project <dir>: the build to reload from")
    if ("--standby" in args && adb) {
      fail("--standby keeps a simulator for `restart`; --adb has none, drop it")
    }
    // No APK boots the device itself: the system UI with nothing installed (`--adb` installs
    // into it later). --project is not "no APK": it builds the one to launch.
    // `--app <device>:<apk>` (repeatable): a topology of devices and their apps.
    // Split APKs (.apks, .apkm, .xapk, a zip or directory of APKs) run as one merged APK.
    val bundleSdk = args.flagValue("--sdk")?.toIntOrNull() ?: SimulatorRuntimeSupport.DEFAULT_SDK
    fun asApk(file: File): File {
      // A prebuilt bundle runs from its own dex-free APK; its classes are checked at conversion.
      if (SimulatorBundle.isBundle(file)) {
        // The virtual device installs a copy of the APK under data/app/, which a bundle's is not
        // without its classes beside it.
        if (adb)
          fail("--adb installs an APK; ${file.name} is a bundle, which has no dex: give its APK")
        return runCatching { SimulatorBundle.read(file).apk }
          .getOrElse { fail(it.message ?: "cannot read the bundle $file") }
      }
      if (!SplitApks.isBundle(file)) return file
      val merged =
        try {
          SplitApks.ensure(file, composeAiCacheDir("simulator").resolve("merged"), bundleSdk)
        } catch (e: SplitApks.Unsupported) {
          fail("cannot merge the split APKs of ${file.name}: ${e.message}")
        }
      System.err.println(
        "compose-preview android-simulator: ${file.name}: ${merged.packageName}'s base and " +
          "${merged.splits.size} split(s) merged into ${merged.apk}",
      )
      return merged.apk
    }
    val appSpecs =
      args.flagValuesAll("--app").map { spec ->
        runCatching { LaunchTopology.parse(spec) }
          .getOrElse { fail(it.message ?: "bad --app $spec") }
          .also { if (!it.apk.exists()) fail("no such APK for --app: ${it.apk}") }
          .let { it.copy(apk = asApk(it.apk)) }
      }
    val positional =
      environment
        .firstPositional(args)
        ?.let { File(it).absoluteFile }
        ?.let { if (it.exists()) asApk(it) else it }
    // `--apps <dir>`: every APK in it installed on the phone, each started only when needed.
    val appDir = args.flagValue("--apps")?.let { AppDirectory(File(it).absoluteFile) }
    val dirApps =
      appDir
        ?.let { dir ->
          runCatching {
            dir.refresh { System.err.println("compose-preview android-simulator: --apps: $it") }
          }
            .getOrElse { fail(it.message ?: "$it") }
        }
        .orEmpty()
    // `--home <launcher.apk>`: the device's home screen is that app's, not the simulator's. With
    // `--apps`, a package of the directory names its APK.
    val homeApk =
      args.flagValue("--home")?.let { home ->
        File(home).absoluteFile.takeIf { it.isFile }
          ?: dirApps.firstOrNull { it.packageName == home }?.let { appDir!!.apk(it).absoluteFile }
          ?: fail("no such APK for --home: $home")
      }
    if (homeApk != null) {
      val clash =
        listOf("--launcher", "--widget", "--adb", "--tile", "--watchface").filter { flag ->
          args.any { it == flag }
        }
      if (clash.isNotEmpty()) {
        fail(
          "--home makes another app the home screen, in place of the simulator's own; " +
            "drop ${clash.joinToString(", ")}",
        )
      }
    }
    val homePackage = homeApk?.let {
      ApkFormFactor.packageOf(it) ?: fail("cannot read the package of --home $it")
    }
    var pairFromProject: File? = null
    val apk =
      positional
        ?: appSpecs.firstOrNull()?.apk
        ?: projectRun?.appApk
        ?: live?.let { reload ->
          if (pairLive != null) {
            System.err.println(
              "compose-preview android-simulator: building ${reload.assembleTask} and ${pairLive.assembleTask} for the paired APKs to launch",
            )
            val (build, built) = reload.assembleWith(pairLive)
            val (phoneApk, watchApk) = built
            if (phoneApk == null || watchApk == null) {
              fail(
                "${reload.assembleTask} ${pairLive.assembleTask} failed:\n" +
                  build.errors.joinToString("\n"),
              )
            }
            pairFromProject = watchApk
            phoneApk
          } else {
            System.err.println(
              "compose-preview android-simulator: building ${reload.assembleTask} for the APK to launch",
            )
            val (build, built) = reload.assemble()
            built ?: fail("${reload.assembleTask} failed:\n" + build.errors.joinToString("\n"))
          }
        }
        // With no app of its own, the device boots to its home app, as a device boots home.
        ?: homeApk
    if (pairFromProject == null && pairLive != null) {
      System.err.println(
        "compose-preview android-simulator: building ${pairLive.assembleTask} for the paired APK to launch",
      )
      val (build, built) = pairLive.assemble()
      pairFromProject =
        built ?: fail("${pairLive.assembleTask} failed:\n" + build.errors.joinToString("\n"))
    }
    if (apk != null && !apk.isFile) fail("no such APK: $apk")
    if (standby && apk == null)
      fail("--standby restarts an app: android-simulator <app.apk> --standby")
    val watchfaceFlag = args.flagValue("--watchface")
    val watchfaceApk =
      watchfaceFlag
        ?.takeIf { it.endsWith(".apk", ignoreCase = true) && File(it).isFile }
        ?.let { File(it).absoluteFile }
    val detected =
      apk?.let { ApkFormFactor.inspect(it) }
        ?: if (watchfaceApk != null)
          ApkFormFactor.Detected(ApkFormFactor.WEAR, null, isWffWatchFace = true)
        else ApkFormFactor.Detected(ApkFormFactor.PHONE, null)
    val isWearTarget =
      detected.isWffWatchFace ||
        detected.formFactor == ApkFormFactor.WEAR ||
        args.flagValue("--form-factor")?.equals(ApkFormFactor.WEAR.id, ignoreCase = true) == true
    val dwfRuntimeFlag = args.flagValue("--dwf-runtime")
    val dwfRuntime =
      when {
        dwfRuntimeFlag.equals("none", ignoreCase = true) ||
          dwfRuntimeFlag.equals("rc", ignoreCase = true) ||
          dwfRuntimeFlag.equals("builtin", ignoreCase = true) -> null
        dwfRuntimeFlag.equals("auto", ignoreCase = true) ->
          DwfRuntimeCommand.resolveAuto(verbose = verbose)
        dwfRuntimeFlag != null ->
          File(dwfRuntimeFlag).absoluteFile.also {
            if (!it.isFile) fail("no such --dwf-runtime APK: $it")
          }
        else -> {
          val explicitEnv =
            (System.getProperty(DwfRuntimeCommand.DWF_RENDERER_APK_SYS_PROP)?.takeIf {
              it.isNotBlank()
            }
              ?: System.getenv(DwfRuntimeCommand.DWF_RENDERER_APK_ENV)?.takeIf { it.isNotBlank() }
              ?: System.getenv(DWF_RUNTIME_ENV)?.takeIf { it.isNotBlank() }
              ?: System.getenv(DWF_RUNTIME_APK_ENV_ALIAS)?.takeIf { it.isNotBlank() })
          if (explicitEnv != null) {
            File(explicitEnv).absoluteFile.also {
              if (!it.isFile) fail("no such --dwf-runtime APK: $it")
            }
          } else if (isWearTarget) {
            DwfRuntimeCommand.resolveAuto(allowAdbPull = false, verbose = verbose)
          } else {
            null
          }
        }
      }
    val useDwfRuntime = detected.isWffWatchFace && dwfRuntime != null

    val java =
      when (val result = SimulatorJava.resolve(args.flagValue("--java"))) {
        is SimulatorJava.Result.Found -> result.java
        is SimulatorJava.Result.NotFound ->
          fail(
            "the simulator needs Java ${SimulatorJava.MIN_FEATURE}+ (Robolectric's simulator " +
              "uses Java 21 APIs). Looked at: ${result.tried.joinToString("; ")}. Pass " +
              "--java <jdk>, or set ${SimulatorJava.ENV}.",
          )
      }
    val androidJar =
      androidJar(listOfNotNull(args.flagValue("--project")?.let(::File), apk, dwfRuntime))
        ?: fail(
          "needs an Android SDK platform's android.jar — set ANDROID_HOME / ANDROID_SDK_ROOT, " +
            "or pass --project, or an APK, in a build whose local.properties has sdk.dir. " +
            "Android Studio's SDK is found where it installs it (~/Android/Sdk, " +
            "~/Library/Android/sdk, %LOCALAPPDATA%\\Android\\Sdk); without Studio, " +
            "`sdkmanager \"platforms;android-36\"` installs the one platform it needs.",
        )
    val simulatorJars = sidecar("lib-simulator")
    val dex2jarJars = sidecar("lib-dex2jar")
    val coreJar =
      simulatorJars.firstOrNull { it.name.startsWith(SIMULATOR_CORE_JAR) }
        ?: fail("lib-simulator/ has no simulator-core jar")
    val wearJar = simulatorJars.firstOrNull {
      it.name.startsWith("$SIMULATOR_WEAR_JAR.") || it.name.startsWith("$SIMULATOR_WEAR_JAR-")
    }
    if (simulatorJars.none { it.name.startsWith(SIMULATOR_HOST_JAR) }) {
      fail("lib-simulator/ has no simulator-host jar")
    }

    // Before provisioning: under the network switch Robolectric needs pre-provisioned android-all.
    val offline = environment.robolectricOfflineProperties(null)
    val robolectricJars =
      SimulatorRuntimeSupport.locateRobolectricJars(environment.ensureAndroidSidecar)
    if (robolectricJars.isEmpty()) {
      fail(
        "Robolectric is missing; looked in " +
          SimulatorRuntimeSupport.sidecarSearchDescription(
            SimulatorRuntimeSupport.LIB_ROBOLECTRIC,
          ) +
          ", then " +
          SimulatorRuntimeSupport.sidecarSearchDescription(
            SimulatorRuntimeSupport.LIB_DAEMON_ANDROID,
          ),
      )
    }
    robolectricMismatch(simulatorJars, robolectricJars)?.let {
      System.err.println("compose-preview android-simulator: warning: $it")
    }

    if ("--prepare-runtime" in args) {
      val requestedSdk =
        args.flagValue("--sdk")?.let { value ->
          val parsed = value.toIntOrNull() ?: fail("--sdk takes an API level, e.g. 35")
          if (parsed !in SIMULATOR_MIN_SDK..SimulatorRuntimeSupport.MAX_SDK) {
            fail(
              "the simulator runs API $SIMULATOR_MIN_SDK to ${SimulatorRuntimeSupport.MAX_SDK} " +
                "(Robolectric's simulator draws with real draw traversals, which need API " +
                "$SIMULATOR_MIN_SDK); --sdk $parsed is outside that",
            )
          }
          parsed
        }
      val sdk =
        (requestedSdk ?: SimulatorRuntimeSupport.DEFAULT_SDK).coerceIn(
          SIMULATOR_MIN_SDK,
          SimulatorRuntimeSupport.MAX_SDK,
        )
      if (offline.isEmpty()) {
        provisionAndroidAll(robolectricJars, sdk)
      }
      println(
        kotlinx.serialization.json
          .buildJsonObject {
            put("ready", true)
            put("sdk", sdk)
            put("java", java.binary.absolutePath)
            put("androidJar", androidJar.absolutePath)
          }
          .toString(),
      )
      return
    }

    if ("--flatten-framework" in args) {
      val requestedSdk =
        args.flagValue("--sdk")?.let { value ->
          val parsed = value.toIntOrNull() ?: fail("--sdk takes an API level, e.g. 37")
          if (parsed !in SIMULATOR_MIN_SDK..SimulatorRuntimeSupport.MAX_SDK) {
            fail(
              "the simulator runs API $SIMULATOR_MIN_SDK to ${SimulatorRuntimeSupport.MAX_SDK}; " +
                "--sdk $parsed is outside that",
            )
          }
          parsed
        }
      val sdk =
        (requestedSdk ?: SimulatorRuntimeSupport.DEFAULT_SDK).coerceIn(
          SIMULATOR_MIN_SDK,
          SimulatorRuntimeSupport.MAX_SDK,
        )
      val robolectricProperties = offline.ifEmpty { provisionAndroidAll(robolectricJars, sdk) }
      val depsDir =
        robolectricProperties["robolectric.dependency.dir"]?.let(::File)
          ?: fail("--flatten-framework requires a provisioned android-all directory")
      val jarName =
        ee.schimke.composeai.simulator.launch.RobolectricAndroidAll.fileName(robolectricJars, sdk)
          ?: fail("cannot resolve android-all jar name for API $sdk")
      val frameworkJar = File(depsDir, jarName)
      if (!frameworkJar.isFile) {
        fail("android-all jar not found for API $sdk: ${frameworkJar.absolutePath}")
      }
      val outFile = args.flagValue("--flat-out")?.let { File(it).absoluteFile }
      val flatClasspath = simulatorJars + robolectricJars + androidJar
      val flattened =
        try {
          SimulatorJvm.flattenFramework(
            java = java.binary,
            classpath = flatClasspath,
            frameworkJar = frameworkJar,
            outFile = outFile,
            sdk = sdk,
          )
        } catch (e: Exception) {
          fail("--flatten-framework failed: ${e.message}")
        }
      println(
        kotlinx.serialization.json
          .buildJsonObject {
            put("flatFramework", flattened.absolutePath)
            put("bytes", flattened.length())
            put("sdk", sdk)
            put("source", frameworkJar.absolutePath)
          }
          .toString(),
      )
      return
    }

    if ("--train-aot" in args) {
      val requestedSdk =
        args.flagValue("--sdk")?.let { value ->
          val parsed = value.toIntOrNull() ?: fail("--sdk takes an API level, e.g. 37")
          if (parsed !in SIMULATOR_MIN_SDK..SimulatorRuntimeSupport.MAX_SDK) {
            fail(
              "the simulator runs API $SIMULATOR_MIN_SDK to ${SimulatorRuntimeSupport.MAX_SDK}; " +
                "--sdk $parsed is outside that",
            )
          }
          parsed
        }
      val sdk =
        (requestedSdk ?: SimulatorRuntimeSupport.DEFAULT_SDK).coerceIn(
          SIMULATOR_MIN_SDK,
          SimulatorRuntimeSupport.MAX_SDK,
        )
      val robolectricProperties = offline.ifEmpty { provisionAndroidAll(robolectricJars, sdk) }
      val outFile = args.flagValue("--aot-out")?.let { File(it).absoluteFile }
      val trainClasspath = simulatorJars + robolectricJars + androidJar
      val trained =
        try {
          SimulatorJvm.trainAotCache(
            java = java.binary,
            classpath = trainClasspath,
            robolectricJvmArgs = SimulatorRuntimeSupport.robolectricJvmArgs(),
            properties = robolectricProperties,
            outFile = outFile,
            maxHeap = args.flagValue("--max-heap"),
            sdk = sdk,
          )
        } catch (e: Exception) {
          fail("--train-aot failed: ${e.message}")
        }
      println(
        kotlinx.serialization.json
          .buildJsonObject {
            put("aotCache", trained.absolutePath)
            put("bytes", trained.length())
            put("sdk", sdk)
            put("java", java.binary.absolutePath)
          }
          .toString(),
      )
      return
    }

    val converterJars = listOfNotNull(coreJar, wearJar) + dex2jarJars
    // The sidecar's androidx.test jars: their classes are the simulator's, and the converter
    // drops an APK's copies of those (and only those) so they cannot shadow them. A test APK's
    // androidx.test classes the simulator lacks (uiautomator, espresso-contrib) stay its own.
    val providedTestJars = robolectricJars.filter(::carriesAndroidxTest)
    val cache = ApkConversionCache(composeAiCacheDir("simulator"))
    val stamp = ApkConversionCache.converterStamp(converterJars + providedTestJars, androidJar)
    // The in-use locks on the cache entries the simulators run from. Kept reachable, and closed
    // only once every simulator has exited ([finish]): a lock whose channel were collected would be
    // released, and another launch could prune the jar from under a running simulator. An update or
    // a reload's rebuilt APK adds its entry here too.
    val inUse = Collections.synchronizedList(mutableListOf<Closeable>())
    fun finish(exit: Int): Nothing {
      synchronized(inUse) { inUse.forEach { runCatching { it.close() } } }
      exitProcess(exit)
    }
    val locked = ConcurrentHashMap.newKeySet<String>()
    /**
     * [apk] converted, cached by content. With [context] (the app a test APK runs against), the
     * app's classes answer the converter's type lookups too, and the cache entry is the pair's.
     */
    val relocationRuntime = simulatorJars + robolectricJars
    val relocationEnabled = System.getenv(LibraryRelocations.ENV) != "0"
    /**
     * [entry]'s classes with the libraries the runtime would break relocated
     * ([LibraryRelocations]); with a [context] (a test APK's app), the app's renames as they are.
     */
    fun relocationOf(
      entry: ApkConversionCache.Entry,
      context: Conversion?,
    ): LibraryRelocations.Outcome {
      if (!relocationEnabled) return LibraryRelocations.Outcome(null, emptyList(), "")
      // A test APK takes its app's renames as they are; an app with none leaves it alone.
      if (context != null && context.relocated.isEmpty()) {
        return LibraryRelocations.Outcome(null, emptyList(), "")
      }
      val contextJar = context?.entry?.classesJar
      return try {
        LibraryRelocations.ensure(
          entry.classesJar,
          LibraryRelocations.stamp(relocationRuntime, contextJar),
        ) { out, previous ->
          val process =
            ProcessBuilder(
                // The APK's classes are parsed here too: in the sandbox, writing only beside them.
                sandboxed(
                  LibraryRelocations.command(
                    java.binary,
                    converterJars,
                    entry.classesJar,
                    out,
                    androidJar,
                    runtime = relocationRuntime,
                    boundary = simulatorJars,
                    context = contextJar,
                    previous = previous,
                  ),
                  write = setOf(out.absoluteFile.parentFile),
                ),
              )
              .redirectError(ProcessBuilder.Redirect.INHERIT)
              .start()
          val summary = process.inputStream.bufferedReader().readText()
          val exit = process.waitFor()
          check(exit == 0) { "the library relocation exited $exit" }
          summary.lineSequence().lastOrNull { it.startsWith("{") } ?: "{}"
        }
      } catch (e: Exception) {
        // The app still runs, on the runtime's copies, as it did before relocation existed.
        System.err.println(
          "compose-preview android-simulator: warning: library relocation failed (${e.message}); " +
            "running on the simulator's copies of shared libraries",
        )
        LibraryRelocations.Outcome(null, emptyList(), "")
      }
    }
    val bundlePlatform = ApkConversionCache.platformOf(androidJar)
    val bundleConverter =
      ApkConversionCache.portableConverterStamp(converterJars + providedTestJars)
    val bundleRelocation = LibraryRelocations.stamp(relocationRuntime, null)
    /** A prebuilt bundle's classes, as they are: nothing converted, nothing relocated. */
    fun bundledConversion(bundle: SimulatorBundle, context: Conversion?): Conversion {
      if (context != null) {
        fail("a test APK runs against an app's APK, not a bundle: give --instrument the app's APK")
      }
      bundle.mismatch(bundleConverter, bundleRelocation)?.let { fail(it) }
      val entry =
        ApkConversionCache.Entry(bundle.classesJar, bundle.manifest.conversion, cached = true)
      return Conversion(bundle.apk, entry, 0, relocated = bundle.manifest.relocated)
    }
    val configuredDexTranslator =
      System.getProperty("composeai.simulator.dexTranslator")
        ?: System.getenv("ANDROID_SIMULATOR_DEX_TRANSLATOR")
    val buildingBundle = args.flagValue("--bundle-out") != null
    val useLazyApksimDex =
      !buildingBundle &&
        instrumentApk == null &&
        when {
          configuredDexTranslator.equals("apksim", ignoreCase = true) -> true
          configuredDexTranslator.equals("dex2jar", ignoreCase = true) -> false
          else -> bundleSdk == 37
        }
    val rewrittenGuava = ConcurrentHashMap<String, Boolean>()
    /**
     * Whether [apk]'s Guava has to be moved out of the simulator's way, which only classes
     * converted ahead can be ([BundledGuava]).
     */
    fun needsRelocation(apk: File): Boolean =
      relocationEnabled &&
        rewrittenGuava.computeIfAbsent("${apk.path}:${apk.length()}:${apk.lastModified()}") {
          val why = runCatching { BundledGuava.rewritten(apk, relocationRuntime) }.getOrNull()
          if (why != null && verbose) {
            System.err.println(
              "compose-preview android-simulator: ${apk.name} has a Guava of its own ($why): " +
                "converting its classes ahead",
            )
          }
          why != null
        }
    /**
     * [apk]'s classes converted; [standalone] those of an APK that runs on a class loader of its
     * own, ahead of the simulator's (the adb device's helpers): its androidx.test is its own then,
     * and there is no clash for its libraries to be relocated out of.
     */
    fun conversionOf(
      apk: File,
      context: Conversion? = null,
      eager: Boolean = false,
      standalone: Boolean = false,
    ): Conversion {
      SimulatorBundle.ownerOf(apk)?.let {
        return bundledConversion(it, context)
      }
      if (context != null && SimulatorBundle.ownerOf(context.apk) != null) {
        fail("a test APK runs against an app's APK, not a bundle: give --instrument the app's APK")
      }
      if (
        !eager &&
          useLazyApksimDex &&
          context == null &&
          (configuredDexTranslator.equals("apksim", ignoreCase = true) || !needsRelocation(apk))
      ) {
        val entry =
          ApkConversionCache.Entry(
            apk,
            "{\"translator\":\"apksim\",\"lazy\":true}",
            cached = false,
          )
        return Conversion(apk, entry, 0L, baseJar = apk)
      }
      val start = System.nanoTime()
      val entryStamp =
        if (standalone) "$stamp-standalone"
        else if (context == null) stamp
        else "$stamp-with-${ApkConversionCache.rememberedSha256(context.apk).take(16)}"
      // The app's classes as converted, not relocated: the test APK's code names them as the app's
      // source did, and is relocated the same way after.
      val contextJars = listOfNotNull(context?.baseJar)
      val entry =
        cache.ensure(
          apk,
          entryStamp,
          // The previous build's relocation, for this one to copy its unchanged classes from: kept
          // in the new entry (the converter's own directory is scratch), before pruning removes it.
          converted = { entryDir, previous ->
            if (previous != null && relocationEnabled && context == null) {
              LibraryRelocations.keepPrevious(previous, entryDir)
            }
          },
        ) { out, previous ->
          System.err.println(
            "compose-preview android-simulator: converting ${apk.name} (once per APK" +
              (if (previous != null) "; reusing the unchanged classes of its previous build)"
              else ")"),
          )
          convert(
            java,
            converterJars,
            apk,
            out,
            androidJar,
            previous,
            contextJars,
            // The androidx.test classes the simulator provides, which are left out: a jar with none
            // of them for [standalone], since with no jar named at all every one is.
            if (standalone) listOf(coreJar) else providedTestJars,
            // dex2jar parses the APK, which may be hostile: in the sandbox, with no network,
            // writing only its cache entry.
            processBuilder = { ProcessBuilder(sandboxed(it, setOf(out.absoluteFile.parentFile))) },
          )
        }
      // Once per entry: a second lock on the same file from this process throws
      // (OverlappingFileLockException), as an update to an APK already running would.
      if (locked.add(entry.classesJar.absolutePath)) inUse += cache.use(entry)
      val relocation =
        if (standalone) LibraryRelocations.Outcome(null, emptyList(), "")
        else relocationOf(entry, context)
      val conversion =
        Conversion(
          apk,
          relocation.jar?.let { entry.copy(classesJar = it) } ?: entry,
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
          baseJar = entry.classesJar,
          relocated = relocation.packages,
        )
      if (relocation.packages.isNotEmpty() && (verbose || !entry.cached)) {
        System.err.println(
          "compose-preview android-simulator: ${apk.name} runs on its own copy of " +
            "${relocation.packages.size} package(s) the simulator also carries " +
            "(${relocation.packages.take(4).joinToString { it.replace('/', '.') }}" +
            (if (relocation.packages.size > 4) ", …" else "") +
            "): ${relocation.summary}",
        )
      }
      if (verbose || !entry.cached) {
        System.err.println(
          "compose-preview android-simulator: classes ${if (entry.cached) "cached" else "converted"} " +
            "in ${conversion.ms} ms: ${entry.classesJar} ${entry.summary}",
        )
      }
      return conversion
    }
    fun classesOf(apk: File): File = conversionOf(apk).entry.classesJar
    // The test APK's classes go on the sandbox's class path after the app's, as `--jar`s do. They
    // are converted against the app's: test code calls into the app (its interfaces' static and
    // default methods among them), and the converter must see those types to call them correctly.
    if (instrumentApk != null && apk == null) {
      fail(
        "--instrument runs a test APK against an app: android-simulator <app.apk> --instrument <test.apk>",
      )
    }
    val instrumentClasses = instrumentApk?.let {
      val converted = conversionOf(it, context = conversionOf(apk!!)).entry.classesJar
      // --android-test: the tests compiled since the base, over the test APK's converted classes.
      projectRun?.testOverlay?.let { overlay ->
        projectTests!!.first.mergeTestJar(overlay, converted)
      } ?: converted
    }
    val pair =
      args
        .flagValue("--pair")
        ?.let { File(it).absoluteFile }
        ?.also { if (!it.exists()) fail("no such APK to pair: $it") }
        ?.let(::asApk) ?: pairFromProject
    if (adb && pair != null) fail("--adb runs one device; drop --pair")
    if (apk == null && pair != null)
      fail("--pair needs the phone's APK: android-simulator <phone.apk> --pair <watch.apk>")
    // Other apps on the same device, each in a simulator of its own (DeviceBus).
    val installs =
      args.flagValuesAll("--install").map { path ->
        File(path)
          .absoluteFile
          .also { if (!it.exists()) fail("no such APK to install: $it") }
          .let(::asApk)
      }
    if (
      installs.isNotEmpty() &&
        apk == null &&
        watchfaceFlag == null &&
        args.flagValue("--form-factor") == null
    ) {
      fail("--install adds apps beside one: android-simulator <app.apk> --install <other.apk>")
    }
    if (adb && (installs.isNotEmpty() || appSpecs.isNotEmpty())) {
      fail("--adb runs one app on one device; drop --install and --app")
    }
    args.flagValue("--bundle-out")?.let { out ->
      writeBundle(
        apk ?: fail("bundle converts an APK: android-simulator bundle <app.apk> -o <app.simapp>"),
        File(out),
        File(environment.firstPositional(args) ?: apk.path),
        { file -> conversionOf(file, eager = true) },
        Triple(bundleConverter, bundlePlatform, bundleRelocation),
      )
      return
    }
    if ("--prepare" in args) {
      if (apk == null && dwfRuntime == null) {
        fail("--prepare converts an APK: android-simulator <app.apk> --prepare")
      }
      val prepared = linkedSetOf<File>()
      if (apk != null) prepared += if (useDwfRuntime) dwfRuntime!! else apk
      if (dwfRuntime != null) prepared += dwfRuntime
      prepared.forEach { println(classesOf(it).absolutePath) }
      pair?.let { println(classesOf(it).absolutePath) }
      installs.forEach { println(classesOf(it).absolutePath) }
      (if (positional == null) appSpecs.drop(1) else appSpecs).forEach {
        println(classesOf(it.apk).absolutePath)
      }
      return
    }

    val device = args.flagValue("--device")
    if (device != null) {
      if (device !in DEVICES) fail("unknown --device $device (${DEVICES.joinToString(", ")})")
      if (args.flagValue("--qualifiers") != null) {
        fail(
          "--device sets the display; drop --qualifiers, or send the qualifiers command after launch",
        )
      }
      if (args.flagValue("--screen-size") != null) {
        fail("--device sets the display; drop --screen-size, or size it with wm size after launch")
      }
    }
    val network = args.flagValue("--network")
    if (network != null) {
      val bad = network.split(',').map { it.trim() }.filter { it !in NETWORK_MODES }
      if (bad.isNotEmpty()) {
        fail("unknown --network ${bad.joinToString(",")} (${NETWORK_MODES.joinToString(", ")})")
      }
    }
    val location =
      args.flagValue("--location")?.let { raw ->
        raw.trim().ifEmpty { fail("--location takes a city name, \"lat,lng\", or \"none\"") }
      } ?: System.getenv(LOCATION_ENV)?.trim()?.takeIf { it.isNotEmpty() }
    val image =
      args.flagValue("--image")?.let { raw ->
        IMAGE_PROFILE_ALIASES[raw.trim().lowercase().replace('-', '_')]
          ?: fail(
            "--image takes ${IMAGE_PROFILES.joinToString(" | ")} (aliases: play, playstore, google, gms, atd, default)",
          )
      }
    val playServices =
      args.flagValue("--play-services")?.also {
        if (it !in PLAY_SERVICES_STATES) {
          fail("--play-services takes ${PLAY_SERVICES_STATES.joinToString(" | ")}")
        }
      }
    val wearCompanion =
      args.flagValue("--wear-companion")?.trim()?.lowercase()?.also {
        if (it !in WEAR_COMPANIONS) {
          fail("--wear-companion takes ${WEAR_COMPANIONS.joinToString(" | ")}")
        }
      }
    val state = fixtures.state
    startServices(reportDir, verbose)
    val firebaseProject = args.flagValue("--firebase-project")
    val inferredFirebaseProject =
      if (firebaseProject.isNullOrBlank()) {
        listOfNotNull(apk, pair)
          .firstNotNullOfOrNull(FirebaseEmulatorProcess::inferProjectIdFromApk)
      } else null
    val firebaseEmulator =
      args.flagValue("--firebase-emulator")?.let { spec ->
        runCatching {
          FirebaseEmulatorProcess.resolve(
            spec = spec,
            projectId = firebaseProject,
            verbose = verbose,
            inferredProjectId = inferredFirebaseProject,
          )
        }
          .getOrElse { fail(it.message ?: "invalid --firebase-emulator: $spec") }
      }
    val wffApks =
      if (useDwfRuntime) listOfNotNull(apk, watchfaceApk).distinctBy { it.canonicalPath }
      else emptyList()
    val watchface =
      when {
        watchfaceApk != null ->
          ApkFormFactor.packageOf(watchfaceApk)
            ?: fail("could not read package name from --watchface APK: $watchfaceApk")
        watchfaceFlag != null -> watchfaceFlag
        useDwfRuntime && apk != null ->
          ApkFormFactor.packageOf(apk)
            ?: fail("could not read package name from Watch Face Format APK: $apk")
        else -> null
      }
    val hostApk = if (useDwfRuntime) dwfRuntime!! else apk
    // --from-snapshot: a named snapshot's data (or a snapshotData directory's), restored before
    // the app's Application is created, and the --state it was saved with when there is no other.
    val fromSnapshot =
      args.flagValue("--from-snapshot")?.let { value ->
        if (adb) fail("--from-snapshot starts a simulator itself; drop --adb")
        if (desktop) fail("--desktop keeps the app's data in its profile; drop --from-snapshot")
        runCatching { NamedSnapshots.resolve(value, hostApk?.let(ApkFormFactor::packageOf)) }
          .getOrElse { fail(it.message ?: "invalid --from-snapshot") }
          .also {
            if (File(it, AgloseSnapshots.ABOUT).isFile) {
              fail("--from-snapshot $value: saved on apksim; start it with --backend aglose")
            }
          }
      }
    val formFactor =
      args.flagValue("--form-factor")?.let {
        ApkFormFactor.byId(it)
          ?: fail("--form-factor takes ${ApkFormFactor.entries.joinToString(" | ") { f -> f.id }}")
      } ?: detected.formFactor
    // A glasses app pairs a phone launcher with its projected activity: on the glasses' display
    // the projected one runs. Without one (a launcher that is itself projected, or a forced
    // `--form-factor glimmer`), the launcher does.
    val launchActivity = detected.projectedActivity.takeIf { formFactor == ApkFormFactor.GLIMMER }
    // Launched as a phone, a glasses app's phone half has its glasses connected to project onto.
    val projectedGlasses = detected.projectedActivity != null && formFactor == ApkFormFactor.PHONE
    if (formFactor != ApkFormFactor.PHONE) {
      System.err.println(
        "compose-preview android-simulator: ${formFactor.id} ${if (hostApk == null) "device" else "app"}; " +
          "display ${formFactor.qualifiers}" +
          (if (args.flagValue("--qualifiers") != null || args.flagValue("--device") != null)
            " (overridden by --qualifiers / --device)"
          else ""),
      )
    }

    // Where the simulator writes the frames the desktop shell draws: shared memory, one file.
    val desktopFrames =
      if (desktop) {
        if (hostApk == null) fail("--desktop runs an app: android-simulator --desktop <app.apk>")
        Files.createTempDirectory("android-simulator-desktop").toFile().let {
          it.deleteOnExit()
          File(it, "frames").also(File::deleteOnExit)
        }
      } else null
    // The directory the shell and a sandboxed simulator share: the frames, the simulator's
    // temporary
    // files (its data directory and /sdcard among them, so the shell can copy out what the app
    // saves), files picked on the host, the proxy's socket, restart snapshots.
    val desktopWork = desktopFrames?.parentFile
    // Files picked on the host, copied for a sandboxed app to read: written only by this process,
    // read-only in the sandbox.
    val desktopInbox =
      if (sandboxed && desktopWork != null) {
        Files.createTempDirectory("android-simulator-inbox").toFile()
      } else null
    val relayPort =
      if (
        sandboxed && desktopWork != null && sandboxNetwork == "proxy" && sandbox.sharesHostLoopback
      )
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
      else null
    // Where a sandboxed app reaches its device's bus: a Unix socket in its work directory, as it
    // reaches the proxy, since a sandbox with a network namespace of its own has no host loopback.
    // Null where the app reaches the bus's loopback port.
    val busSocketOf: (String) -> File? = { device ->
      if (sandboxed && desktopWork != null) File(desktopWork, "bus-$device.sock") else null
    }
    val sandboxProperties =
      if (!sandboxed || desktopWork == null) emptyMap()
      else
        buildMap {
          put("java.io.tmpdir", File(desktopWork, "tmp").also(File::mkdirs).path)
          if (sandboxNetwork == "proxy") {
            put(PROXY_SOCKET_PROPERTY, File(desktopWork, "proxy.sock").path)
            // Where the sandbox shares the host's loopback, the profile allows the relay's port
            // alone, so it is fixed now: a free one, left for the relay to take.
            relayPort?.let { put(PROXY_PORT_PROPERTY, "$it") }
          }
        }
    // Raster tiles under the simulator's maps, kept between launches (inside a sandbox, in its
    // own work directory, the one place it writes).
    val mapTilesProperties =
      args
        .flagValue("--map-tiles")
        ?.takeIf { it != "none" }
        ?.let { spec ->
          val cache =
            if (sandboxed && desktopWork != null) File(desktopWork, "map-tiles")
            else composeAiCacheDir("simulator").resolve("map-tiles")
          mapOf(MAP_TILES_PROPERTY to spec, MAP_TILES_CACHE_PROPERTY to cache.absolutePath)
        } ?: emptyMap()
    // Digital Asset Links for Restore Credentials: the mode, and copies read instead of the
    // network.
    val assetLinksProperties = runCatching {
      assetLinksProperties(
        args.flagValue("--asset-links"),
        args.flagValuesAll("--asset-links-file"),
      )
    }
      .getOrElse { fail(it.message ?: "invalid --asset-links") }
    // The app's data between launches: --profile <dir>, the per-user default, or none.
    val desktopProfile =
      when {
        !desktop || "--no-profile" in args -> null
        args.flagValue("--profile") != null ->
          DesktopProfile(File(args.flagValue("--profile")!!).absoluteFile)
        else ->
          DesktopProfile.defaultFor(
            hostApk?.let(ApkFormFactor::packageOf) ?: hostApk!!.nameWithoutExtension,
          )
      }
    val headless =
      "--headless" in args ||
        // An agent's channel shows nothing by default: a window opening over the user's work for
        // every test is a distraction. --window brings it back, to watch the agent drive the app.
        (agentControl != null && "--window" !in args) ||
        // The shell draws the frames; the simulator JVM shows nothing itself.
        desktop ||
        scenarioFile != null ||
        instrumentApk != null ||
        GraphicsEnvironment.isHeadless()
    if (headless && control == null && !adb && instrumentApk == null) {
      System.err.println(
        "compose-preview android-simulator: no display, so no window; pass --control stdio to drive the app " +
          "headless.",
      )
    }
    val hasDwf =
      !useDwfRuntime &&
        (apk?.let(ApkDwfExtractor::hasDeclarativeWatchFace) == true ||
          watchfaceApk?.let(ApkDwfExtractor::hasDeclarativeWatchFace) == true)
    val themeFromWatchfaceProp =
      when {
        "--no-theme-from-watchface" in args ->
          mapOf("composeai.simulator.themeFromWatchface" to "false")
        "--theme-from-watchface" in args ->
          mapOf("composeai.simulator.themeFromWatchface" to "true")
        else -> emptyMap()
      }
    val simulatorCacheDir = composeAiCacheDir("simulator")
    val dwfPushCompilerProps = buildMap {
      val cliCp = System.getProperty("java.class.path").orEmpty()
      if (cliCp.isNotBlank()) put("composeai.simulator.dwfExtractorClasspath", cliCp)
      put("composeai.simulator.dwfJava", java.binary.absolutePath)
      put(
        "composeai.simulator.dwfRobolectricClasspath",
        robolectricJars.joinToString(File.pathSeparator) { it.path },
      )
      put("composeai.simulator.dwfCacheRoot", simulatorCacheDir.absolutePath)
      System.getProperty("composeai.cli.skikoDir")
        ?.takeIf { it.isNotBlank() }
        ?.let { put("composeai.simulator.dwfSkikoDir", it) }
    }
    val globalStatusBar = "--global-status-bar" in args
    val hasPairedWatch = pair != null || appSpecs.any { LaunchTopology.isWatch(it.device) }
    if (globalStatusBar && formFactor != ApkFormFactor.WEAR && !hasPairedWatch) {
      fail("--global-status-bar is only supported on Wear OS (--form-factor wear)")
    }
    val defaultSdk =
      maxOf(
        SimulatorRuntimeSupport.DEFAULT_SDK,
        detected.minSdkVersion ?: 0,
        if (globalStatusBar) GLOBAL_STATUS_BAR_MIN_SDK else 0,
      )
    args.flagValue("--sdk")?.let { value ->
      val requested = value.toIntOrNull() ?: fail("--sdk takes an API level, e.g. 35")
      if (requested !in SIMULATOR_MIN_SDK..SimulatorRuntimeSupport.MAX_SDK) {
        val reason =
          "the simulator runs API $SIMULATOR_MIN_SDK to ${SimulatorRuntimeSupport.MAX_SDK} " +
            "(Robolectric's simulator draws with real draw traversals, which need API " +
            "$SIMULATOR_MIN_SDK); --sdk $requested is outside that"
        // An --instrument run still says why it has no results, where its results would be.
        if (instrumentApk != null) writeInstrumentError(args.flagValue("--test-json"), reason)
        fail(reason)
      }
      if (globalStatusBar && requested < GLOBAL_STATUS_BAR_MIN_SDK) {
        fail(
          "--global-status-bar requires --sdk $GLOBAL_STATUS_BAR_MIN_SDK " +
            "(Wear OS 7.1 Canary, API 37.2); --sdk $requested is too old",
        )
      }
    }
    val deskClockSize =
      args.flagValue("--size")?.let {
        DeskClock.size(it)
          ?: fail("--size is ${DeskClock.SIZES.keys.joinToString(", ")} or points, not $it")
      } ?: DeskClock.DEFAULT_SIZE
    val stillSize =
      args.flagValue("--still-size")?.let {
        it.toIntOrNull()?.takeIf { n -> n in 16..2048 } ?: fail("--still-size takes 16 to 2048 px")
      }
    val options =
      Options(
        sdk =
          (args.flagValue("--sdk")?.toIntOrNull() ?: defaultSdk).coerceIn(
            SIMULATOR_MIN_SDK,
            SimulatorRuntimeSupport.MAX_SDK,
          ),
        qualifiers =
          (args.flagValue("--qualifiers")
              ?: when {
                deskClock && device == null ->
                  if (stillFile != null) DeskClock.qualifiers(stillSize ?: STILL_SIZE, 1.0)
                  else
                    DeskClock.qualifiers(
                      if ("--screensaver" in args) SCREENSAVER_SIZE else deskClockSize,
                      DesktopLaunch.hostScale(),
                    )
                // AI glasses' display is the size the glasses have, not the window's.
                desktop && device == null && formFactor == ApkFormFactor.GLIMMER ->
                  GlassesInput.qualifiers(DesktopLaunch.hostScale())
                desktop && device == null -> DesktopLaunch.qualifiers(DesktopLaunch.hostScale())
                else -> formFactor.qualifiers
              })
            .let { qualifiers ->
              val size = args.flagValue("--screen-size") ?: return@let qualifiers
              if (!Regex("[1-9][0-9]*x[1-9][0-9]*").matches(size)) {
                fail("--screen-size takes the display's pixels, e.g. 1080x2400")
              }
              withScreenSize(qualifiers, size)
            },
        formFactor = formFactor.id,
        globalStatusBar = globalStatusBar,
        launchActivity = launchActivity,
        projectedGlasses = projectedGlasses,
        device = device,
        network = network,
        location = location,
        image = image,
        playServices = playServices,
        wearCompanion = wearCompanion,
        disablePlugins =
          args
            .flagValuesAll("--disable-plugin")
            .flatMap { it.split(",") }
            .map(String::trim)
            .filter(String::isNotEmpty),
        state = state ?: fromSnapshot?.let(NamedSnapshots::state),
        firebaseEmulator = firebaseEmulator?.emulatorSpec,
        firebaseProject = firebaseEmulator?.projectId ?: firebaseProject,
        firebaseLive = "--firebase-live" in args,
        fontScale = args.flagValue("--font-scale"),
        // A test run gets a device's fingerprint: Robolectric's ("robolectric") makes Compose's
        // test rule use Robolectric's idling strategy, which assumes the test thread is the main
        // one, and Espresso actions then stopped waiting for Compose's recompositions.
        fingerprint =
          args.flagValue("--fingerprint") ?: if (instrumentApk != null) TEST_FINGERPRINT else null,
        model = args.flagValue("--model"),
        maxHeap =
          args.flagValue("--max-heap")?.also {
            if (!Regex("[0-9]+[kKmMgG]?").matches(it)) fail("--max-heap takes a size, e.g. 2g")
          } ?: defaultMaxHeap(physicalMemoryBytes()),
        headless = headless,
        // With --adb this process drives the simulator's channel, client or not.
        control = control != null || adb,
        installProviders = "--no-providers" !in args,
        showAgent = "--hide-agent" !in args,
        findings = args.flagValuesAll("--findings").joinToString(",").ifEmpty { null },
        findingsIgnore = args.flagValuesAll("--findings-ignore").joinToString(",").ifEmpty { null },
        anrTimeoutMs =
          args.flagValue("--anr-timeout")?.let {
            val seconds = it.toDoubleOrNull()
            if (seconds == null || seconds < 0) fail("--anr-timeout takes seconds, or 0 for off")
            (seconds * 1000).toLong()
          },
        screenReader =
          "--screen-reader" in args ||
            scenarioInputMode == INPUT_MODE_SCREEN_READER ||
            scenarioInputMode == INPUT_MODE_SWITCH,
        privacyCanaries = "--privacy-canaries" in args,
        dontKeepActivities = "--dont-keep-activities" in args,
        detectLeaks = "--detect-leaks" in args,
        strictMode = "--strict-mode" in args,
        logNetwork =
          args.flagValue("--log-network")?.let { raw ->
            val level = raw.trim().lowercase()
            if (level !in setOf("none", "basic", "headers", "body")) {
              fail("unknown --log-network $raw (basic, headers, body, none)")
            }
            if ("--no-inspect-network" in args && level != "none") {
              fail("--log-network cannot be used with --no-inspect-network")
            }
            level
          },
        inspectNetwork =
          when {
            "--no-inspect-network" in args -> NetworkInspection.OFF
            "--inspect-network" in args || "--privacy-canaries" in args -> NetworkInspection.RECORD
            else -> NetworkInspection.READY
          },
        networkReplay =
          args.flagValue("--network-replay")?.let { raw ->
            if ("--no-inspect-network" in args) {
              fail("--network-replay cannot be used with --no-inspect-network")
            }
            val file = File(raw).absoluteFile.normalize()
            if (!file.isFile) fail("no such --network-replay HAR file: $raw")
            file.path
          },
        networkReplayMiss =
          args.flagValue("--network-replay-miss")?.let { raw ->
            val mode = raw.trim().lowercase()
            if (mode !in setOf("fail", "pass", "error")) {
              fail("unknown --network-replay-miss $raw (fail, pass, error)")
            }
            mode
          },
        pcap = args.flagValue("--pcap")?.let { File(it).absolutePath },
        displays = args.flagValuesAll("--display"),
        // A device with nothing started on it, or one showing or pushing a watch face, shows its
        // system UI underneath any launched activity.
        launcher =
          hostApk == null ||
            adb ||
            "--launcher" in args ||
            // A phone under `am instrument` has its launcher running: tests press HOME, and pin
            // and resize widgets on it.
            (instrumentApk != null && formFactor != ApkFormFactor.WEAR) ||
            (watchface != null && formFactor == ApkFormFactor.WEAR) ||
            hasDwf ||
            detected.isWatchFacePushClient ||
            // A watch puts the app's complication sources on its face and its Wear Widgets in its
            // carousel, as a person would after installing it.
            (formFactor == ApkFormFactor.WEAR &&
              detected.hasWearSurfaces &&
              "--no-auto-surfaces" !in args) ||
            args.flagValuesAll("--widget").isNotEmpty() ||
            args.flagValuesAll("--tile").isNotEmpty(),
        // As `am instrument`, which starts the app's process but none of its activities.
        noLaunch =
          hostApk == null ||
            adb ||
            instrumentApk != null ||
            (watchface != null && formFactor == ApkFormFactor.WEAR),
        widgets = args.flagValuesAll("--widget"),
        tiles = args.flagValuesAll("--tile"),
        watchface = watchface,
        wffApks = wffApks,
        // --adb's device runs a JDWP agent in every simulator it starts, and its own -w.
        debug = if (adb) null else debugOptions(args),
        jvmOptions =
          (when {
            deskClock -> DeskClock.JVM_OPTIONS
            desktop -> DesktopLaunch.JVM_OPTIONS
            else -> emptyList()
          }) +
            (System.getenv(JVM_OPTIONS_ENV)?.trim()?.split(Regex("\\s+"))?.filter {
              it.isNotEmpty()
            } ?: emptyList()) +
            args.flagValuesAll("--jvm-opt"),
        properties =
          themeFromWatchfaceProp +
            (if ("--no-auto-surfaces" in args) {
              mapOf("composeai.simulator.autoSurfaces" to "false")
            } else {
              emptyMap()
            }) +
            (desktopFrames?.let(DesktopLaunch::properties) ?: emptyMap()) +
            (if (deskClock) DeskClock.properties(DeskClock.DOZE_FRAME_MS) else emptyMap()) +
            sandboxProperties +
            dwfPushCompilerProps +
            listOfNotNull(homePackage?.let { HOME_PROPERTY to it }) +
            listOfNotNull(fromSnapshot?.let { SimulatorSupervisor.RESTORE_PROPERTY to it.path }) +
            // A desktop app's under its profile, which its sandbox may write.
            mapOf(
              NamedSnapshots.DIR_PROPERTY to
                (desktopProfile?.let { File(it.dir, "snapshots") } ?: NamedSnapshots.root()).path,
            ) +
            // A device with a screen lock: end-to-end encrypted backup, for Restore Credentials
            // and `disableIfNoEncryptionCapabilities`, as `biometric` `secure` sets it later.
            (if ("--screen-lock" in args) mapOf("composeai.simulator.screenLock" to "true")
            else emptyMap()) +
            // What the device's browser is ([browserMode]); unset (`none`), a link is handed off
            // (a `handoff` event).
            browserMode(
                args.flagValue("--browser"),
                desktop = desktop,
                unattended = instrumentApk != null || scenarioFile != null,
              )
              .takeIf { it != BROWSER_NONE }
              ?.let { mapOf(BROWSER_PROPERTY to it) }
              .orEmpty() +
            // What the app's WebView is ([webViewProperties]): Chromium's unless --webview none.
            webViewProperties(args.flagValue("--webview")) +
            // The default display's cutout, as the emulator's cutout overlays shape one.
            args.flagValue("--cutout")?.let { mapOf(CUTOUT_PROPERTY to it) }.orEmpty() +
            audioProperties(args.flagValue("--audio"), args.flagValue("--audio-record")) +
            mapTilesProperties +
            assetLinksProperties +
            httpProxyProperties +
            fakeServicesProperties +
            userCaProperties +
            instrumentProperties(
              projectRun?.testResourceApk ?: instrumentApk,
              instrumentClasses,
              args.flagValue("--tests"),
              args.flagValue("--test-report"),
              args.flagValue("--test-json"),
              args.flagValue("--coverage-out"),
              args.flagValue("--additional-test-output-dir"),
            ),
      )
    // Absolute: a sandboxed simulator starts in a directory of its own, and mounts absolute paths.
    val pluginJars =
      try {
        SimulatorJvm.resolvePluginJars(args.flagValuesAll("--plugin").map(::File))
      } catch (e: IllegalArgumentException) {
        fail(e.message ?: "invalid --plugin path")
      }
    val extraJars =
      args.flagValuesAll("--jar").map { File(it).absoluteFile } + listOfNotNull(instrumentClasses)
    val robolectricProperties =
      offline.ifEmpty { provisionAndroidAll(robolectricJars, options.sdk) } +
        try {
          RobolectricRepository.properties()
        } catch (e: IllegalArgumentException) {
          fail(e.message ?: "bad ${RobolectricRepository.ENV}")
        }
    // Per APK, since --adb installs and --pair launch APKs other than the first. Memoised by path,
    // size and modification time: a restart of the same APK does not re-read it, while a rebuild
    // or update written over the same path (live reload, `update`) does.
    val hostNatives = ConcurrentHashMap<String, HostNatives>()
    val dwfDirs = ConcurrentHashMap<String, Optional<File>>()
    fun compiledDwfDir(sourceApk: File): File? {
      val stamp = "${sourceApk.absolutePath}:${sourceApk.length()}:${sourceApk.lastModified()}"
      return dwfDirs
        .computeIfAbsent(stamp) {
          Optional.ofNullable(
            ApkDwfExtractor.extractAndCompile(
              apk = sourceApk,
              javaBinary = java.binary,
              robolectricJars = robolectricJars,
              cacheRoot = simulatorCacheDir,
              verbose = verbose,
              prepareSkikoNative = environment.prepareSkikoNative,
            ),
          )
        }
        .orElse(null)
    }
    fun commandFor(launch: SimulatorSupervisor.Launch, options: Options): List<String> {
      val apkStamp =
        "${launch.apk.absolutePath}:${launch.apk.length()}:${launch.apk.lastModified()}"
      val natives = hostNatives.computeIfAbsent(apkStamp) { hostNatives(launch.apk, options) }
      val compiledDirs =
        if (options.wffApks.isNotEmpty()) emptyList()
        else {
          buildList {
            compiledDwfDir(launch.apk)?.let(::add)
            if (watchfaceApk != null && watchfaceApk.canonicalFile != launch.apk.canonicalFile) {
              compiledDwfDir(watchfaceApk)?.let(::add)
            }
          }
            .distinctBy { it.canonicalPath }
        }
      val dwfProperties =
        if (compiledDirs.isNotEmpty()) {
          mapOf(
            "composeai.simulator.dwfDir" to
              compiledDirs.joinToString(File.pathSeparator) { it.absolutePath },
          )
        } else {
          emptyMap()
        }
      val extraWffProp =
        if (options.wffApks.isEmpty() && watchfaceApk != null) {
          mapOf("composeai.simulator.wffApks" to watchfaceApk.absolutePath)
        } else {
          emptyMap()
        }
      options.debug?.let {
        System.err.println(
          "compose-preview android-simulator: debugger: ${launch.apk.name}'s JVM serves JDWP on " +
            "127.0.0.1:${it.port} (jdb -attach 127.0.0.1:${it.port})" +
            if (it.suspend) "; it waits for one to attach" else "",
        )
      }
      val launchClasspath = simulatorJars + pluginJars + robolectricJars + androidJar
      val hotSwapProperties =
        if (live != null) mapOf(SimulatorJvm.PROPERTY_HOT_SWAP to "true") else emptyMap()
      if (live == null && java.feature >= 24) {
        SimulatorJvm.maybeTrainAotCacheInBackground(
          java = java.binary,
          classpath = launchClasspath,
          robolectricJvmArgs = SimulatorRuntimeSupport.robolectricJvmArgs(),
          properties = robolectricProperties,
          maxHeap = options.maxHeap,
          sdk = options.sdk,
        )
      }
      return simulatorCommand(
        java = java.binary,
        classpath = launchClasspath,
        apk = launch.apk,
        classes = launch.classes + extraJars,
        options =
          options.copy(
            // The libraries' own properties first, so a launch's (or the user's) win.
            properties =
              natives.properties +
                dwfProperties +
                extraWffProp +
                hotSwapProperties +
                options.properties +
                launch.properties,
            libraryPath = natives.libraryPath,
          ),
        robolectricProperties = robolectricProperties,
        robolectricJvmArgs = SimulatorRuntimeSupport.robolectricJvmArgs(),
      )
    }

    /** The APK (and its converted classes) under every live-reload overlay. */
    val bases = ConcurrentHashMap<SimulatorSupervisor, Conversion>()

    /**
     * `reload`: compiles the project and restarts the app on the result — changed classes over the
     * converted APK, relinked resources, or a rebuilt APK when only packaging delivers the change.
     */
    fun reload(live: LiveReload, supervisor: SimulatorSupervisor, command: JsonObject): JsonObject {
      val start = System.nanoTime()
      val keepData = command.boolean("keepData") ?: (command.boolean("clearData") != true)
      val plan =
        synchronized(live) {
          live.prepare(
            bases.getValue(supervisor).apk,
            full = command.boolean("full") == true,
            compile = command.boolean("compile") != false,
            dexNames = !bases.getValue(supervisor).translatedAsLoaded,
          )
        }
      fun JsonObject.with(vararg extra: Pair<String, kotlinx.serialization.json.JsonElement>) =
        JsonObject(
          this +
            extra +
            ("totalMs" to JsonPrimitive(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))),
        )
      return when (plan) {
        is LiveReload.Plan.Failed ->
          throw IllegalStateException(
            "the build failed; the app keeps running.\n" + plan.build.errors.joinToString("\n"),
          )
        is LiveReload.Plan.Unchanged -> buildJsonObject {
            put("mode", "unchanged")
            put("build", plan.build.toJson())
          }
            .with()
        is LiveReload.Plan.Overlay -> {
          // Composable edits go into the running app: no new JVM, no relaunch, state kept. Any
          // other change, or a swap the simulator refuses, restarts as before.
          val swap =
            if (command.boolean("hotswap") == false) LiveReload.Swap.Restart("hotswap: false")
            else live.hotSwap(plan)
          val skipped =
            when (swap) {
              is LiveReload.Swap.Restart -> swap.reason
              is LiveReload.Swap.Classes -> {
                val asked =
                  supervisor.ask(
                    buildJsonObject {
                      put("cmd", "hotswap")
                      put("dir", plan.overlay!!.path)
                      put(
                        "classes",
                        kotlinx.serialization.json.JsonArray(swap.names.map(::JsonPrimitive)),
                      )
                    },
                    HOT_SWAP_TIMEOUT_MS,
                  )
                val answer = asked.getOrNull()
                if (answer?.boolean("swapped") == true) {
                  live.applied()
                  return buildJsonObject {
                    put("mode", "hotswap")
                    put("build", plan.build.toJson())
                    put("classesChanged", swap.names.size)
                    put(
                      "classes",
                      kotlinx.serialization.json.JsonArray(
                        swap.names.take(MAX_LISTED_CLASSES).map(::JsonPrimitive),
                      ),
                    )
                    put("hotswap", answer)
                    put("prepareMs", plan.prepareMs)
                  }
                    .with()
                }
                answer?.string("reason") ?: asked.exceptionOrNull()?.message ?: "no answer"
              }
            }
          val restarted =
            supervisor.restart(
              SimulatorSupervisor.Launch(
                plan.resourceApk,
                listOfNotNull(plan.overlay) + bases.getValue(supervisor).entry.classesJar,
              ),
              keepData,
              reason = "reload",
              settle = command.boolean("settle") != false,
            )
          live.applied()
          JsonObject(restarted - "totalMs")
            .with(
              "mode" to JsonPrimitive(if (plan.resources) "resources" else "classes"),
              "build" to plan.build.toJson(),
              "classesChanged" to JsonPrimitive(plan.changedClasses.size),
              "classes" to
                kotlinx.serialization.json.JsonArray(
                  plan.changedClasses.take(MAX_LISTED_CLASSES).map(::JsonPrimitive),
                ),
              "resourcesChanged" to JsonPrimitive(plan.resources),
              "resourceIdsChanged" to JsonPrimitive(plan.resourceIds),
              "prepareMs" to JsonPrimitive(plan.prepareMs),
              "hotswapSkipped" to JsonPrimitive(skipped),
            )
        }
        is LiveReload.Plan.Rebuild -> {
          val converted = conversionOf(plan.apk)
          bases[supervisor] = converted
          val restarted =
            supervisor.restart(
              SimulatorSupervisor.Launch(plan.apk, listOf(converted.entry.classesJar)),
              keepData,
              reason = "reload",
              settle = command.boolean("settle") != false,
            )
          JsonObject(restarted - "totalMs")
            .with(
              "mode" to JsonPrimitive("apk"),
              "why" to JsonPrimitive(plan.reason),
              "build" to plan.build.toJson(),
              "conversion" to converted.toJson(),
            )
        }
      }
    }

    /** `update`: another APK (a rebuild of this one) in a fresh simulator, keeping the data. */
    fun update(supervisor: SimulatorSupervisor, command: JsonObject): JsonObject {
      val next =
        command.string("apk")?.let { File(it).absoluteFile }
          ?: throw IllegalArgumentException("update needs `apk`, the path of the new APK")
      require(next.isFile) { "no such APK: $next" }
      val keepData = command.boolean("keepData") ?: (command.boolean("clearData") != true)
      if (keepData) {
        val running = ApkFormFactor.packageOf(supervisor.launch.apk)
        val updated = ApkFormFactor.packageOf(next)
        require(running == updated) {
          "$next is $updated, not $running: its data cannot carry over (pass keepData: false)"
        }
      }
      val converted = conversionOf(next)
      bases[supervisor] = converted
      val restarted =
        supervisor.restart(
          SimulatorSupervisor.Launch(next, listOf(converted.entry.classesJar)),
          keepData,
          reason = "update",
          settle = command.boolean("settle") != false,
        )
      return JsonObject(restarted + ("conversion" to converted.toJson()))
    }

    // The simulator --project builds (reload, standby): the first app's.
    var reloadable = PHONE
    // The shell's `desktop` command answers from here (--desktop).
    var desktopSession: DesktopSession? = null
    // `--browser host`'s broker: the `browser` command answers from here.
    var browserBroker: BrowserBroker? = null
    // The host's browser shows a window when the app does: not without a display, with
    // --headless, or for an agent's channel without --window.
    val browserHeadless =
      "--headless" in args ||
        GraphicsEnvironment.isHeadless() ||
        (agentControl != null && !desktop && "--window" !in args)
    fun browserEvent(json: JsonObject) {
      if (agentControl != null) PairedLaunch.emit(json.toString())
      else PairedLaunch.log("compose-preview android-simulator: $json")
    }
    // Robolectric's native runtime assets, warmed once without any app and read-only to every
    // sandboxed one (RuntimeAssetCache); set once the system package is known, below.
    var runtimeAssets: () -> File? = { null }
    fun supervise(
      device: String?,
      conversion: Conversion,
      given: Options,
      emit: (String) -> Unit = PairedLaunch::emit,
      properties: Map<String, String> = emptyMap(),
    ): SimulatorSupervisor {
      // --from-snapshot is the first JVM's data, not every replacement's: a restart that clears
      // the data (or keeps it, from the running app) must not bring the snapshot back.
      val options = given.copy(properties = given.properties - SimulatorSupervisor.RESTORE_PROPERTY)
      val launch =
        SimulatorSupervisor.Launch(
          conversion.apk,
          listOf(conversion.entry.classesJar),
          given.properties.filterKeys { it == SimulatorSupervisor.RESTORE_PROPERTY } + properties,
        )
      if (verbose) {
        System.err.println(
          "compose-preview android-simulator: ${device?.let { "$it: " } ?: ""}" +
            commandFor(launch, options).joinToString(" "),
        )
      }
      return SimulatorSupervisor(
          device = device,
          initial = launch,
          command = { launch ->
            val command = commandFor(launch, options)
            if (desktopWork == null) command
            else
              sandboxed(
                command,
                write = setOfNotNull(desktopWork, desktopProfile?.dir?.also(File::mkdirs)),
                network =
                  if (sandboxNetwork == "host") SandboxPolicy.Network.HOST
                  else SandboxPolicy.Network.NONE,
                home = File(desktopWork, "home").also(File::mkdirs),
                // Robolectric's android-all jars, where its resolver finds them when no
                // provisioned directory is named: the Maven local repository's, read-only.
                read = setOfNotNull(robolectricMavenDir(), desktopInbox),
                readAt =
                  runtimeAssets()?.let {
                    mapOf(File(desktopWork, "tmp/${RuntimeAssetCache.ASSETS_DIR}") to it)
                  } ?: emptyMap(),
                loopbackPorts = setOfNotNull(relayPort),
              )
          },
          emit = emit,
          log = PairedLaunch::log,
          control = control != null,
          extraCommand = { supervisor, cmd, json ->
            when (cmd) {
              "screenshot" -> hostBars[device ?: ""]?.screenshot(supervisor, json)
              "update" -> update(supervisor, json)
              // Null without --browser host: the simulator's own, if it has one.
              "browser" -> browserBroker?.command(json)
              "desktop" ->
                desktopSession?.command(json)
                  ?: throw IllegalStateException("desktop answers in a --desktop launch")
              "hosts" ->
                desktopSession?.hosts(json)
                  ?: throw IllegalStateException("hosts answers in a sandboxed --desktop launch")
              "reload" -> {
                val targetLive =
                  when {
                    live != null && (device == null || device == reloadable) -> live
                    pairLive != null && device == WATCH -> pairLive
                    else -> null
                  }
                targetLive?.let { reload(it, supervisor, json) }
                  ?: throw IllegalStateException(
                    if (live != null) "reload is $reloadable's: --project builds that app"
                    else "reload needs a launch with --project <dir>, the app's Gradle build",
                  )
              }
              else -> null
            }
          },
          // Only when something can bring the app back (a reload command or --live): otherwise
          // the launch would wait on after its simulator exited.
          // An app started on demand (--apps) never does: its exit lets it be started again.
          outliveExits =
            !options.onDemand && outlivesExits(live != null, control != null, liveWatch),
          // The watch of a pair is not what reloads: no second JVM waiting for it.
          // Nor while debugging: the standby's JDWP agent would want the debugger's port, which
          // the running JVM holds. A restart stops the old JVM first, so it keeps the port.
          standby =
            standby &&
              control != null &&
              (device == null || device == reloadable) &&
              options.debug == null,
          hideDisplay = desktop || (headless && !adb),
          // A restart's snapshot of the app's data, where a sandboxed simulator can write it.
          scratch = desktopWork?.takeIf { sandboxed },
        )
        .also {
          bases[it] = conversion
          it.event(conversion.event())
        }
    }
    val systemApk =
      SystemApk.ensure(composeAiCacheDir("simulator").resolve("system"), formFactor, options.sdk)
    if (sandboxed && desktopWork != null) {
      val warmed by lazy {
        RuntimeAssetCache(composeAiCacheDir("simulator").resolve("sandbox-runtime")).warm(
          "sdk=${options.sdk};" +
            // As Robolectric names its copies: by each jar's path, size and modification time.
            robolectricJars.joinToString(";") {
              "${it.absolutePath}:${it.length()}:${it.lastModified()}"
            } +
            ";$robolectricProperties",
        ) { tmp ->
          warmRuntime(
            commandFor(
              SimulatorSupervisor.Launch(systemApk, emptyList()),
              // The system package has no launcher activity: boot it as `--adb` does.
              options.copy(
                noLaunch = true,
                properties =
                  options.properties.filterKeys { it !in DESKTOP_ONLY_PROPERTIES } +
                    ("java.io.tmpdir" to tmp.path),
              ),
            ),
            verbose,
            log = File(tmp.parentFile, "warm-up.log"),
          )
        }
      }
      runtimeAssets = { warmed }
    }
    /** The installed APK's classes, or none for the system package. */
    fun bootCommand(installed: File): List<String> =
      commandFor(
        SimulatorSupervisor.Launch(
          installed,
          if (installed == systemApk) emptyList() else listOf(classesOf(installed)),
        ),
        options,
      )

    // Others on this machine may join the session (LocalShare, `attach`): its own channel's, or
    // the window's below. Not a launch that hands its stdin to the simulator's JVM.
    val shareName =
      apk?.nameWithoutExtension
        ?: args.flagValue("--project")?.let { File(it).absoluteFile.normalize().name }
        ?: "device"
    val share =
      if (
        args.flagValue("--control") != null &&
          scenarioFile == null &&
          instrumentApk == null &&
          (adb ||
            hostApk != null ||
            installs.isNotEmpty() ||
            appSpecs.isNotEmpty() ||
            appDir != null)
      )
        LocalShare.ofStdio(shareName)
      else null

    if (adb) {
      if (args.flagValue("--data-layer") != null)
        fail("--adb and --data-layer agent are not combined yet")
      // The device draws nothing itself (the simulator JVM owns the window), so its AWT use — the
      // gRPC endpoint's image scaling — stays out of the macOS Dock and app switcher. Set before
      // the
      // toolkit starts; `java.awt.headless` would be too late, `isHeadless()` above having cached
      // it.
      System.setProperty("apple.awt.UIElement", "true")
      val consolePort = DeviceHost.freeConsolePort()
      val (width, height, dpi) = displayPixels(options.qualifiers, options.device)
      val config =
        VirtualDevice.Config(
          formFactor = formFactor,
          sdk = options.sdk,
          consolePort = consolePort,
          avdName =
            when {
              formFactor == ApkFormFactor.WEAR -> "Compose_Preview_Watch"
              formFactor == ApkFormFactor.TV -> "Compose_Preview_TV"
              formFactor == ApkFormFactor.GLIMMER -> "Compose_Preview_AI_Glasses"
              formFactor == ApkFormFactor.XR -> "Compose_Preview_XR"
              formFactor == ApkFormFactor.QUEST -> "Compose_Preview_Quest"
              formFactor == ApkFormFactor.CAR -> "Compose_Preview_Car"
              options.device.equals("foldable", ignoreCase = true) ||
                options.device.equals("foldable-folded", ignoreCase = true) ->
                "Compose_Preview_Foldable"
              options.device.equals("tablet", ignoreCase = true) -> "Compose_Preview_Tablet"
              options.device.equals("desktop", ignoreCase = true) -> "Compose_Preview_Desktop"
              else -> "Compose_Preview_Phone"
            },
          dir =
            composeAiCacheDir("simulator").resolve("devices/emulator-$consolePort").also {
              it.deleteRecursively()
              it.mkdirs()
            },
          systemApk = systemApk,
          widthPx = width,
          heightPx = height,
          densityDpi = dpi,
          fingerprint = options.fingerprint,
          devicePreset = options.device,
        )
      val virtual =
        VirtualDevice(
          config,
          simulatorCommand = { installed ->
            bootCommand(installed).also {
              if (verbose)
                System.err.println("compose-preview android-simulator: ${it.joinToString(" ")}")
            }
          },
          onLine = { line ->
            if (control != null) {
              synchronized(System.out) {
                println(line)
                System.out.flush()
              }
            }
          },
          log = { if (verbose) System.err.println("compose-preview android-simulator: $it") },
          convertClasses = { conversionOf(it, eager = true, standalone = true).entry.classesJar },
        )
      val grpcPort =
        args.flagValue("--grpc-port")?.let { it.toIntOrNull() ?: fail("--grpc-port takes a port") }
          ?: DeviceHost.grpcPortFor(consolePort)
      exitProcess(
        DeviceHost(virtual, grpcPort, control = control != null, initialApk = hostApk).run(),
      )
    }
    if (
      hostApk == null &&
        scenarioFile == null &&
        installs.isEmpty() &&
        appSpecs.isEmpty() &&
        appDir == null
    ) {
      val command = bootCommand(systemApk)
      if (verbose)
        System.err.println("compose-preview android-simulator: ${command.joinToString(" ")}")
      exitProcess(ProcessBuilder(command).inheritIO().runTiedToLauncher())
    }
    val effectiveHostApk = hostApk ?: systemApk
    // The normal and `--pair` launches run behind a SimulatorSupervisor (`restart`, `update`).
    val conversion = conversionOf(effectiveHostApk)
    // What the APK uses that the simulator cannot run, or only simulates: before it starts.
    val blockers by lazy {
      val natives = hostNatives(conversion.apk, options)
      ApkBlockers.of(
        conversion.apk,
        conversion.baseJar,
        ApkBlockers.hostLibrariesIn(natives.libraryPath.map(::File).filter(File::isDirectory)) +
          natives.properties[ElfLoader.PROPERTY]
            ?.let { ElfLoader.served(File(it)) }
            .orEmpty()
            .map { it.removePrefix("lib").removeSuffix(".so") },
      )
    }
    if ("--blockers" in args) {
      println(
        buildJsonObject {
          put("apk", conversion.apk.path)
          put("blockers", ApkBlockers.toJson(blockers))
        }
          .toString(),
      )
      finish(0)
    }
    if (desktop && blockers.isNotEmpty()) {
      System.err.println("compose-preview android-simulator: before it starts, the app uses:")
      blockers.forEach { System.err.println("  ${it.line()}") }
    }
    // What every reload compares against: the classes this APK was built from.
    live?.recordBaseline()
    pairLive?.recordBaseline()
    val classes = conversion.entry.classesJar

    // The APK argument is the first app of its device: the watch's for a Wear app, else the
    // phone's. --pair adds the watch's, --install apps beside it, --app any device's.
    val primaryDevice = primaryDevice(formFactor)
    if (pair != null && primaryDevice == WATCH) {
      fail(
        "--pair pairs a watch with a phone app; this is a Wear app (use --app to say which is which)",
      )
    }
    // `--apps <dir> --index`: each app the index has not seen run, started on its own, headless
    // and without an activity, long enough to tell its label and launcher icons; then exit.
    if (appDir != null && "--index" in args)
      finish(indexApps(appDir, options, ::conversionOf, ::supervise))
    // The release's system apps (lib-apps/): on a phone of several apps, or with --system-apps.
    val systemAppsAsked = "--system-apps" in args
    val systemAppsOff = "--no-system-apps" in args
    if (systemAppsAsked) {
      val clash =
        listOfNotNull(
          "--adb".takeIf { adb },
          "--instrument".takeIf { instrumentApk != null },
          "--desktop".takeIf { desktop },
          "--data-layer".takeIf { args.flagValue("--data-layer") != null },
          "--system-apps' --no-system-apps".takeIf { systemAppsOff },
        )
      if (clash.isNotEmpty()) {
        fail("--system-apps installs apps beside this one; drop ${clash.joinToString(", ")}")
      }
      if (primaryDevice == WATCH) fail("--system-apps installs a phone's apps; this is a watch")
    }
    val systemApps by lazy {
      SystemAppBundles.usable(SystemAppBundles.dir(), bundleConverter, bundleRelocation) {
        System.err.println("compose-preview android-simulator: $it")
      }
    }
    fun wantsSystemApps(apps: List<LaunchTopology.App>): Boolean =
      !systemAppsOff &&
        !LaunchTopology.isWatch(apps.first().device) &&
        !adb &&
        instrumentApk == null &&
        !desktop &&
        args.flagValue("--data-layer") == null &&
        (systemAppsAsked || apps.size > 1 || appSpecs.isNotEmpty() || appDir != null)
    val apps = buildList {
      add(
        if (positional == null && appSpecs.isNotEmpty()) appSpecs.first()
        else LaunchTopology.App(primaryDevice, effectiveHostApk),
      )
      val first = first()
      pair?.let { add(LaunchTopology.App(WATCH, it)) }
      installs.forEach { add(LaunchTopology.App(first.device, it)) }
      addAll(if (positional == null) appSpecs.drop(1) else appSpecs)
      // The home app is on the first device, in the background unless it is the first app.
      if (homeApk != null && none { it.device == first.device && it.apk == homeApk }) {
        add(LaunchTopology.App(first.device, homeApk))
      }
      // The directory's other apps: installed on the first device, none of them started.
      val present = filter { it.device == first.device }.map { ApkFormFactor.packageOf(it.apk) }
      for (app in dirApps) {
        if (app.packageName in present) continue
        add(LaunchTopology.App(first.device, appDir!!.apk(app).absoluteFile, lazy = true))
      }
      // The system apps, as the directory's are: installed, started only when needed, and never
      // over an app of the same package the launch already has.
      if (wantsSystemApps(this)) {
        val installed = filter { it.device == first.device }.map { ApkFormFactor.packageOf(it.apk) }
        val added = systemApps.filter { it.manifest.packageName !in installed }
        added.forEach { add(LaunchTopology.App(first.device, it.apk, lazy = true)) }
        if (systemAppsAsked && systemApps.isEmpty()) {
          System.err.println(
            "compose-preview android-simulator: --system-apps: this install has no system apps " +
              "(${SystemAppBundles.DIR}/), so the device keeps its code-less stand-ins",
          )
        }
      }
    }
    // The package and process names each APK chose reach its simulator's command line (and a
    // sandbox's mounts): refused unless they are Android's own.
    for (app in apps.distinctBy { it.apk }) {
      runCatching {
        AndroidNames.requireValid(
          app.apk,
          ApkFormFactor.packageOf(app.apk),
          ApkFormFactor.processesOf(app.apk),
        )
      }
        .onFailure { fail(it.message ?: "$it") }
    }
    // Each app's other processes (android:process), each a simulator of its own started when
    // something calls into it; --one-process runs every component in the app's one simulator.
    val topology =
      if ("--one-process" in args) apps
      else LaunchTopology.withProcesses(apps) { ApkFormFactor.processesOf(it) }
    if (appDir != null && LaunchTopology.isWatch(topology.first().device)) {
      fail("--apps installs a phone's apps; this device is a watch")
    }
    if (homeApk != null && LaunchTopology.isWatch(topology.first().device)) {
      fail("--home sets a phone's home app; this device is a watch")
    }

    val dataLayerMode = args.flagValue("--data-layer")
    if (dataLayerMode != null) {
      if (dataLayerMode != "agent") fail("--data-layer supports only `agent`")
      if (topology.count { it.process == null } > 1) {
        fail("--data-layer agent plays the paired device itself; drop --pair, --install and --app")
      }
      if (control == null) fail("--data-layer agent needs --control stdio: the agent is the peer")
      val device = primaryDevice
      if (scenarioFile != null) {
        val exit =
          ScenarioRunner.runWithPairedSession(
            scenarioFile = scenarioFile,
            reportDir = reportDir!!,
            expectedDevices = 1,
            verbose = verbose,
            browserMode = scenarioBrowser,
            inputMode = scenarioInputMode,
            prologue = scenarioPrologue,
            storeLocale = scenarioStoreLocale,
            storeDevice = scenarioStoreDevice,
            storeOutBase = scenarioStoreOutBase,
            storeLayoutOverride = scenarioStoreLayout,
            storeOutOverride = scenarioStoreOut,
            storeCleanOverride = scenarioStoreClean,
            updateGoldens = updateGoldens,
            goldenCell = matrixCell?.name,
          ) { input, output ->
            val supervisor =
              supervise(
                null,
                conversion,
                options.copy(dataLayer = DataLayerNode(hubPort = 0, device = device, agent = true)),
                emit = output,
              )
            PairedLaunch(
                listOf(device to supervisor),
                control = true,
                input = input,
                output = output,
              )
              .run()
          }
        live?.close()
        finish(exit)
      }
      val supervisor =
        supervise(
          null,
          conversion,
          options.copy(dataLayer = DataLayerNode(hubPort = 0, device = device, agent = true)),
        )
      finish(PairedLaunch(listOf(device to supervisor), control = true).run())
    }
    /** `--live`: every settled edit under the project's sources reloads [supervisor]. */
    fun watch(live: LiveReload, supervisor: SimulatorSupervisor) {
      live.watch { changed ->
        val first = changed.first()
        supervisor.execute {
          System.err.println(
            "compose-preview android-simulator: ${changed.size} source change(s) (${first.fileName}…); reloading",
          )
          val event =
            try {
              JsonObject(
                mapOf("event" to JsonPrimitive("reload")) +
                  reload(live, supervisor, JsonObject(emptyMap())),
              )
            } catch (e: Exception) {
              System.err.println("compose-preview android-simulator: reload failed: ${e.message}")
              buildJsonObject {
                put("event", "reload")
                put("ok", false)
                put("error", e.message ?: "$e")
              }
            }
          supervisor.event(event)
        }
      }
    }

    // A lone --app still names its device, which a plain launch would call the phone.
    if (topology.size > 1 || appSpecs.isNotEmpty() || appDir != null) {
      val exit =
        if (scenarioFile != null) {
          // The topology's aliases, so a step's `device: <package>` matches its app's events.
          val topologyAliases = AtomicReference<Map<String, String>>(emptyMap())
          ScenarioRunner.runWithPairedSession(
            scenarioFile = scenarioFile,
            reportDir = reportDir!!,
            // Only the apps started with the launch say ready; --apps' others start when needed.
            expectedDevices = topology.count { !it.lazy },
            verbose = verbose,
            browserMode = scenarioBrowser,
            inputMode = scenarioInputMode,
            prologue = scenarioPrologue,
            deviceAliases = { topologyAliases.get() },
            storeLocale = scenarioStoreLocale,
            storeDevice = scenarioStoreDevice,
            storeOutBase = scenarioStoreOutBase,
            storeLayoutOverride = scenarioStoreLayout,
            storeOutOverride = scenarioStoreOut,
            storeCleanOverride = scenarioStoreClean,
            updateGoldens = updateGoldens,
            goldenCell = matrixCell?.name,
          ) { input, output ->
            launchTopology(
              topology,
              conversion,
              options,
              pairQualifiers = args.flagValue("--pair-qualifiers"),
              conversionOf = ::conversionOf,
              supervise = { name, conv, own, emit -> supervise(name, conv, own, emit) },
              onNames = { first -> reloadable = first },
              onAliases = { topologyAliases.set(it) },
              onPrimary = { if (live != null && liveWatch) watch(live, it) },
              input = input,
              output = output,
              appDir = appDir,
              busSocketOf = busSocketOf,
            )
          }
        } else {
          launchTopology(
            topology,
            conversion,
            options,
            pairQualifiers = args.flagValue("--pair-qualifiers"),
            conversionOf = ::conversionOf,
            supervise = { name, conv, own, emit -> supervise(name, conv, own, emit) },
            onNames = { first -> reloadable = first },
            onPrimary = { if (live != null && liveWatch) watch(live, it) },
            appDir = appDir,
            busSocketOf = busSocketOf,
          )
        }
      live?.close()
      pairLive?.close()
      finish(exit)
    }

    // A lone app's device has its world too (`--no-world` drops it), on a bus of its own: the app
    // is its only node. An instrumented run keeps its device to itself.
    val loneWorld =
      if ("--no-world" in args || instrumentApk != null) null
      else {
        val bus = DataLayerHub().start()
        busSocketOf(primaryDevice)?.let(bus::listenOn)
        DeviceWorld.start(primaryDevice, bus, dataLayer = null)
      }
    val loneOptions =
      loneWorld?.let {
        val hub = busSocketOf(primaryDevice)?.path ?: it.bus.port.toString()
        options.copy(
          properties =
            options.properties +
              LaunchManifest.Bus(hub, world = true).properties() +
              hostBarProperties,
        )
      } ?: options
    if (hostStatusBar) loneWorld?.let { hostBars[""] = HostStatusBar(it) }

    // --android-test: the app's classes compiled since the base ahead of its converted jar, and its
    // relinked resources when they changed, as a `reload` restarts with them.
    val instrumentLaunch =
      SimulatorSupervisor.Launch(
        projectRun?.appResourceApk ?: effectiveHostApk,
        listOfNotNull(projectRun?.appOverlay) + classes,
      )
    if (instrumentApk != null && (shards > 1 || pool)) {
      finish(
        runShards(
          shards,
          args.flagValue("--test-json"),
          args.flagValue("--test-report"),
          verbose,
          pool,
        ) { index, dir ->
          commandFor(
            instrumentLaunch,
            options.copy(
              properties = InstrumentationShards.properties(options.properties, index, shards, dir),
            ),
          )
        },
      )
    }
    if (control == null && live == null && scenarioFile == null) {
      // A window only: nothing to supervise, so the simulator has the terminal to itself.
      val command =
        commandFor(
          if (instrumentApk != null) instrumentLaunch
          else SimulatorSupervisor.Launch(effectiveHostApk, listOf(classes)),
          loneOptions,
        )
      if (verbose)
        System.err.println("compose-preview android-simulator: ${command.joinToString(" ")}")
      val testJson = args.flagValue("--test-json")?.takeIf { instrumentApk != null }
      // A report left by an earlier run must not pass for this one's.
      testJson?.let { File(it).absoluteFile.delete() }
      val exit = ProcessBuilder(command).inheritIO().runTiedToLauncher()
      if (exit != 0 && testJson != null && !File(testJson).absoluteFile.exists()) {
        writeInstrumentError(
          testJson,
          "the simulator exited $exit before reporting any test (a crash while starting the " +
            "app or the tests); its output above says why",
        )
      }
      finish(exit)
    }
    if (scenarioFile != null) {
      val exit =
        ScenarioRunner.runWithPairedSession(
          scenarioFile = scenarioFile,
          reportDir = reportDir!!,
          expectedDevices = 1,
          verbose = verbose,
          browserMode = scenarioBrowser,
          inputMode = scenarioInputMode,
          prologue = scenarioPrologue,
          storeLocale = scenarioStoreLocale,
          storeDevice = scenarioStoreDevice,
          storeOutBase = scenarioStoreOutBase,
          storeLayoutOverride = scenarioStoreLayout,
          storeOutOverride = scenarioStoreOut,
          storeCleanOverride = scenarioStoreClean,
          updateGoldens = updateGoldens,
          goldenCell = matrixCell?.name,
        ) { input, output ->
          // `--browser host`: the broker answers the `browser` command, and its events go to the
          // scenario with the simulator's.
          var scenarioSupervisor: SimulatorSupervisor? = null
          if (browserHost) {
            browserBroker =
              BrowserLaunch.broker(
                browserHeadless,
                BrowserLaunch.link { scenarioSupervisor!! },
                { output(it.toString()) },
                PairedLaunch::log,
              )
          }
          val supervisor =
            supervise(
              null,
              conversion,
              loneOptions,
              emit = BrowserLaunch.tap(output) { browserBroker },
            )
          scenarioSupervisor = supervisor
          PairedLaunch(
              listOf(primaryDevice to supervisor),
              control = true,
              input = input,
              output = output,
            )
            .run()
        }
      browserBroker?.close()
      live?.close()
      finish(exit)
    }
    if (desktop) {
      // The launcher's name and icon for the window, and a window class of the app's own, so a
      // dock groups the window with the entry `desktop install` wrote rather than with "java".
      val launcherInfo = runCatching { ApkLauncherInfo.read(effectiveHostApk) }.getOrNull()
      val desktopPackage =
        launcherInfo?.packageName
          ?: ApkFormFactor.packageOf(effectiveHostApk)
          ?: effectiveHostApk.nameWithoutExtension
      DesktopLaunch.nameX11WindowClass(DesktopLaunch.wmClass(desktopPackage))
      val face = if (deskClock) apk?.let(DeskClock::read) else null
      val ambientAfter =
        args.flagValue("--ambient-after")?.let {
          it.toIntOrNull()?.takeIf { n -> n >= 0 }
            ?: fail("--ambient-after takes seconds, 0 for never")
        }
      val title = launcherInfo?.label ?: desktopPackage
      // A Glimmer app's own display is the glasses': fixed in size, played with the touchpad.
      val glassesApp = formFactor == ApkFormFactor.GLIMMER && device == null
      val icons = launcherInfo?.let(DesktopLaunch::windowIcons).orEmpty()
      val windowFactory: ((DesktopInput) -> ShellWindow)? =
        when {
          !deskClock -> null
          stillFile != null -> { input ->
            StillWriter(
              desktopFrames!!,
              stillFile,
              everyS =
                args.flagValue("--still-every")?.let {
                  it.toIntOrNull()?.takeIf { n -> n >= 1 } ?: fail("--still-every takes seconds")
                } ?: STILL_EVERY_S,
              mode =
                when {
                  "--still-ambient" in args -> StillWriter.Mode.AMBIENT
                  "--still-awake" in args -> StillWriter.Mode.AWAKE
                  else -> StillWriter.Mode.PEEK
                },
              sizePx = stillSize ?: STILL_SIZE,
              round = "--still-square" !in args,
              input = input,
              log = PairedLaunch::log,
              canvas =
                args.flagValue("--still-canvas")?.let {
                  Screensaver.size(it) ?: fail("--still-canvas takes <width>x<height>, not $it")
                },
              afterWrite = args.flagValue("--still-window")?.let(Screensaver::showOnWindow),
            )
          }
          else -> { input ->
            DeskClockWindow(
              desktopFrames!!,
              title,
              deskClockSize,
              input,
              icons,
              ambientAfterS =
                ambientAfter
                  ?: if ("--screensaver" in args) SCREENSAVER_AMBIENT_AFTER_S
                  else DeskClock.DEFAULT_AMBIENT_AFTER_S,
              alwaysOnTop = "--no-on-top" !in args,
              fullScreen = "--screensaver" in args,
              tray = "--tray" in args,
              stateFile = desktopProfile?.dir?.let { File(it, DESK_CLOCK_STATE) },
              shape =
                (args.flagValue("--window-shape") ?: "auto").also {
                  if (it !in listOf("auto", "clip", "square")) {
                    fail("--window-shape is auto, clip or square, not $it")
                  }
                },
            )
          }
        }
      // With no agent of its own, the window's session is one an agent can still join.
      val windowShare = if (agentControl == null) LocalShare.ofWindow(shareName) else null
      val joined = share ?: windowShare
      val session =
        DesktopSession(
          frames = desktopFrames!!,
          profile = desktopProfile,
          links = args.flagValue("--links") ?: "ask",
          icons = icons,
          initialTitle = title,
          initialWidthDp = if (glassesApp) GlassesInput.WIDTH_DP else DesktopLaunch.WIDTH_DP,
          blockers = blockers,
          initialHeightDp = if (glassesApp) GlassesInput.HEIGHT_DP else DesktopLaunch.HEIGHT_DP,
          glasses = glassesApp,
          glassesFrames =
            if (projectedGlasses) DesktopLaunch.glassesFrames(desktopFrames!!) else null,
          agentOutput =
            if (agentControl != null) PairedLaunch::emit
            else windowShare?.let { s -> { line -> s.line(line) } },
          log = PairedLaunch::log,
          browser =
            if (!browserHost) null
            else
              { link ->
                BrowserLaunch.broker(browserHeadless, link, ::browserEvent, PairedLaunch::log)
              },
          inbox = desktopInbox,
          copyOut =
            desktopWork
              ?.takeIf { sandboxed }
              ?.let { work ->
                { source, target -> SandboxFiles.copyOut(sandbox, setOf(work), source, target) }
              },
          proxy =
            sandboxProperties[PROXY_SOCKET_PROPERTY]?.let { socket ->
              { onBlocked, approvals ->
                SandboxProxy(
                    File(socket),
                    allowHosts,
                    allowHostPorts,
                    onBlocked,
                    approvals = approvals,
                  )
                  .start()
              }
            },
          hostApproval = hostApproval,
          windowFactory = windowFactory,
          deskClockStyle =
            face?.let {
              val values =
                args.flagValuesAll("--style").associate { spec ->
                  DeskClockStyle.parseStyle(spec)
                    ?: fail("--style takes <setting>=<option>, not $spec")
                }
              val flavor = args.flagValue("--flavor")
              val stateFile = desktopProfile?.dir?.let { File(it, DESK_CLOCK_STYLE) }
              val factory:
                (
                  (JsonObject) -> java.util.concurrent.CompletableFuture<JsonObject>,
                ) -> DeskClockStyle =
                { send ->
                  DeskClockStyle(send, PairedLaunch::log, values, flavor, stateFile)
                }
              factory
            },
          deskClockComplications =
            face?.let { f ->
              val choices =
                args.flagValuesAll("--complication").associate { spec ->
                  DeskClockComplications.parseChoice(spec)
                    ?: fail(
                      "--complication takes <slot>=weather|battery|sun|none|<package>/<class>[@<type>], not $spec",
                    )
                }
              // `--weather <place|lat,lon|off>`; by default the city of the host's time zone.
              val place =
                when (val w = args.flagValue("--weather")) {
                  null -> HostData.placeOfZone()
                  "off",
                  "none" -> null
                  else -> w
                }
              val openMeteo =
                System.getenv(OPEN_METEO_ENV)
                  ?.takeIf { it.isNotBlank() }
                  ?.let { OpenMeteo(forecastBase = it, geocodingBase = it) } ?: OpenMeteo()
              val factory:
                (
                  (JsonObject) -> java.util.concurrent.CompletableFuture<JsonObject>,
                ) -> DeskClockComplications =
                { send ->
                  DeskClockComplications(
                    f,
                    send,
                    PairedLaunch::log,
                    launchChoices = choices,
                    stateFile = desktopProfile?.dir?.let { File(it, DESK_CLOCK_COMPLICATIONS) },
                    weatherPlace = place,
                    weather = openMeteo,
                  )
                }
              factory
            },
          recordFile = recordFile,
          initialRecordState = initialRecordState(fixtures.state),
        )
      desktopSession = session
      browserBroker = session.browserBroker
      // The data the app had when it last closed, put back before its Application starts.
      val restore =
        desktopProfile
          ?.takeIf { it.hasSnapshot() }
          ?.let { mapOf(SimulatorSupervisor.RESTORE_PROPERTY to it.snapshot.path) } ?: emptyMap()
      if (verbose && desktopProfile != null) {
        System.err.println(
          "compose-preview android-simulator: --desktop profile ${desktopProfile.dir}" +
            if (restore.isEmpty()) " (new)" else "",
        )
      }
      val supervisor =
        supervise(null, conversion, loneOptions, emit = session::onLine, properties = restore)
      session.submit = { line ->
        joined?.person(line)
        supervisor.submit(line)
      }
      joined?.onClient = { name, here ->
        session.notice(if (here) "$name joined this session" else "$name left")
      }
      session.end = supervisor::close
      session.start()
      val exit =
        PairedLaunch(
            listOf(primaryDevice to supervisor),
            control = agentControl != null || windowShare != null,
            input =
              session.agentInput(
                (windowShare?.input(null) ?: System.`in`).reader(Charsets.UTF_8),
              ),
            output = windowShare?.let { s -> { line -> s.line(line) } } ?: PairedLaunch::emit,
          )
          .run()
      session.flushRecording()
      // Without following links: the app could write in the shared directory.
      desktopFrames.parentFile?.let(SandboxFiles::deleteTree)
      desktopInbox?.let(SandboxFiles::deleteTree)
      finish(exit)
    }
    var browserSupervisor: SimulatorSupervisor? = null
    if (browserHost) {
      browserBroker =
        BrowserLaunch.broker(
          browserHeadless,
          BrowserLaunch.link { browserSupervisor!! },
          ::browserEvent,
          PairedLaunch::log,
        )
    }
    val stdioRecorder = recordFile?.let { file ->
      ee.schimke.composeai.simulator.scenario.ScenarioRecorder(
        name = file.nameWithoutExtension,
        initialState = initialRecordState(fixtures.state),
      )
    }
    val baseEmit: (String) -> Unit =
      BrowserLaunch.tap(
        if (browserHost && agentControl == null) { _ -> } else PairedLaunch::emit,
      ) {
        browserBroker
      }
    val emitWithRecorder: (String) -> Unit =
      if (stdioRecorder == null) {
        baseEmit
      } else {
        { line ->
          if (line.contains("\"event\":")) {
            runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(line)
                  as? kotlinx.serialization.json.JsonObject
              }
              .getOrNull()
              ?.let(stdioRecorder::onEvent)
          }
          baseEmit(line)
        }
      }
    val supervisor = supervise(null, conversion, loneOptions, emit = emitWithRecorder)
    browserSupervisor = supervisor
    if (live != null && liveWatch) watch(live, supervisor)
    val exit =
      PairedLaunch(
          listOf(primaryDevice to supervisor),
          control = agentControl != null,
          onCommandLine =
            stdioRecorder?.let { rec ->
              { line ->
                runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(line)
                      as? kotlinx.serialization.json.JsonObject
                  }
                  .getOrNull()
                  ?.let(rec::onCommand)
              }
            },
        )
        .run()
    if (recordFile != null) {
      val result = stdioRecorder!!.writeTo(recordFile)
      PairedLaunch.log(
        "android-simulator: recorded ${result.stepCount} step(s) to ${recordFile.path}" +
          if (result.stateYaml != null) " (+ ${recordFile.nameWithoutExtension}.state.yaml)"
          else "",
      )
    }
    browserBroker?.close()
    live?.close()
    finish(exit)
  }

  private fun initialRecordState(
    stateJson: String?,
  ): Map<String, kotlinx.serialization.json.JsonElement> {
    if (stateJson.isNullOrBlank()) return emptyMap()
    val obj =
      runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(stateJson)
          as? kotlinx.serialization.json.JsonObject
      }
        .getOrNull() ?: return emptyMap()
    return obj.filterKeys { it !in setOf("schema", "name", "description", "devices") }
  }

  /**
   * A [topology] of devices and apps, each app in a simulator JVM of its own, as each app runs in a
   * process of its own:
   * - the apps of one device share a device bus (`DeviceBus`, over a [DataLayerHub] relay) and know
   *   each other's manifests; the device's first app is on screen, the others start their process
   *   in the background without an activity, as an app does when something calls into it, and come
   *   on screen when started (`DeviceApps`): the device's name follows the app on its screen;
   * - devices share the Wearable Data Layer, one node each, which delivers between the same package
   *   on both sides; a watch is drawn round with the rotary input (`--pair-qualifiers`), and the
   *   first device keeps the launch's display options.
   *
   * Each simulator is a `device` of the control channel ([LaunchTopology.names]); a command naming
   * none goes to the app on the first device's screen.
   */
  private fun launchTopology(
    topology: List<LaunchTopology.App>,
    first: Conversion,
    options: Options,
    pairQualifiers: String?,
    conversionOf: (File) -> Conversion,
    supervise: (String, Conversion, Options, (String) -> Unit) -> SimulatorSupervisor,
    onNames: (String) -> Unit,
    onPrimary: (SimulatorSupervisor) -> Unit,
    /** The routes' aliases (a package or device to an app's name), live as screens change. */
    onAliases: (Map<String, String>) -> Unit = {},
    input: java.io.Reader = System.`in`.reader(Charsets.UTF_8),
    output: (String) -> Unit = PairedLaunch::emit,
    /** `--apps`: the directory whose apps are [topology]'s lazy ones, and their index. */
    appDir: AppDirectory? = null,
    /** Where a sandboxed app reaches its device's bus, if not at its loopback port. */
    busSocketOf: (String) -> File? = { null },
  ): Int {
    val backends = runCatching {
      LaunchTopology.backends(args.flagValuesAll("--backend"), topology)
    }
      .getOrElse { fail(it.message ?: "$it") }
    val apksimDevices = backends.filterValues { it == LaunchTopology.APKSIM }.keys
    // Before anything starts: a device apksim has no profile for is refused, not run as a phone.
    runCatching {
      topology
        .filter { it.device in apksimDevices && it.process == null }
        .forEach(::apksimProfileOf)
    }
      .onFailure { fail(it.message ?: "$it") }
    // An apksim device in a Wear pairing joins the Data Layer hub through undocumented apksim
    // internals: only with --experimental (ApksimPeer). Elsewhere it runs on no hub.
    val experimental = ApksimPeer.FLAG in args
    val watches =
      topology
        .filter { app ->
          LaunchTopology.isWatch(app.device) ||
            (LaunchTopology.formFactorHint(app.device) == null &&
              ApkFormFactor.detect(app.apk) == ApkFormFactor.WEAR)
        }
        .map { it.device }
    val topologyDevices = LaunchTopology.devices(topology)
    ApksimPeer.refusal(apksimDevices, topologyDevices, watches, experimental)?.let(::fail)
    val apksimOnHub = experimental && apksimDevices.isNotEmpty() && topologyDevices.size > 1
    if (apksimOnHub) System.err.println(ApksimPeer.WARNING)
    // apksim runs every component of an app in its one process: no simulator per process.
    @Suppress("NAME_SHADOWING")
    val topology = topology.filter { it.device !in apksimDevices || it.process == null }
    val (names, aliases) =
      runCatching {
        LaunchTopology.names(topology) { ApkFormFactor.packageOf(it) ?: it.nameWithoutExtension }
      }
        .getOrElse { fail(it.message ?: "$it") }
    onNames(names.first())
    val screens = LaunchTopology.Screens(topology, names, aliases)
    onAliases(screens.aliases)
    val devices = LaunchTopology.devices(topology)
    val primaryDevice = topology.first().device
    val dataLayer = if (devices.size > 1) DataLayerHub().start() else null
    // Set once the session is made: the hub starts a lazy app through it.
    var session: PairedLaunch? = null
    // Each simulator's address on its device's bus: its package, or the process it runs.
    val packages = topology.map {
      it.process ?: ApkFormFactor.packageOf(it.apk) ?: it.apk.nameWithoutExtension
    }
    // Every device has a bus, its world on it (`system_server`'s services); `--no-world` keeps a
    // bus only where a device has several apps, and no world on it.
    val withWorld = "--no-world" !in args
    val buses =
      devices
        .filter { it !in apksimDevices }
        .filter { device -> withWorld || topology.count { it.device == device } > 1 }
        .associateWith { device ->
          val lazy = topology.indices.filter { topology[it].device == device && topology[it].lazy }
          if (lazy.isEmpty()) return@associateWith DataLayerHub().start()
          DataLayerHub(
              startOnDemand = { pkg ->
                val i = lazy.firstOrNull { packages[it] == pkg }
                // Started off the hub's thread: a first start converts the APK's classes.
                if (i != null) Thread({ session?.ensure(names[i]) }, "start-$pkg").start()
                i != null
              },
              onFrame = { frame -> appDir?.let { learnFrom(it, frame) } },
            )
            .start()
        }
        .onEach { (device, bus) -> busSocketOf(device)?.let(bus::listenOn) }
    // On the bus before any app joins: an app asks it for its services as it starts.
    val worlds =
      if (!withWorld) emptyMap()
      else buses.mapValues { (device, bus) -> DeviceWorld.start(device, bus, dataLayer) }
    if (hostStatusBar) {
      topology.indices.forEach { i ->
        worlds[topology[i].device]?.let { hostBars[names[i]] = HostStatusBar(it) }
      }
    }
    // Each device of several apps has one /sdcard, which all of them see.
    val sdcards =
      buses.keys.associateWith {
        java.nio.file.Files.createTempDirectory("compose-preview-$it-sdcard").toFile()
      }
    // An app of several processes keeps one data directory, which each of its processes opens.
    val processData =
      topology
        .filter { app -> app.process == null && LaunchTopology.processesOf(topology, app).size > 1 }
        .associate { app ->
          (app.device to app.apk) to
            java.nio.file.Files.createTempDirectory("compose-preview-process-data").toFile()
        }
    val hasWatch = devices.any(LaunchTopology::isWatch)
    fun optionsOf(app: LaunchTopology.App): Options {
      var own =
        deviceOptions(options, topology, primaryDevice, hasWatch, pairQualifiers, app)
          // A device --app named picks its devices: section; one the launcher named (phone,
          // watch) goes by the app's form factor, as a lone launch does.
          .copy(
            stateDevice = app.device.takeIf { d -> topology.any { it.named && it.device == d } },
          )
      processData[app.device to app.apk]?.let { data ->
        own =
          own.copy(
            properties =
              own.properties +
                // Its default process first, as the manifest names it.
                LaunchManifest.Processes(ApkFormFactor.processesOf(app.apk), app.process, data)
                  .properties(),
          )
        // Another process of the app: its components alone, nothing on screen until an activity
        // declared there starts (`DeviceApps`), when it has a window as a background app does.
        if (app.process != null) {
          val runsActivities = app.process in ApkFormFactor.activityProcessesOf(app.apk)
          own =
            own.copy(
              noLaunch = true,
              launcher = false,
              headless = own.headless || !runsActivities,
              launchActivity = null,
              widgets = emptyList(),
              tiles = emptyList(),
              watchface = null,
              displays = emptyList(),
              properties = own.properties + ("composeai.simulator.device.background" to "true"),
            )
        }
      }
      dataLayer?.let { own = own.copy(dataLayer = DataLayerNode(it.port, app.device)) }
      buses[app.device]?.let { bus ->
        own =
          own.copy(
            properties =
              own.properties +
                LaunchManifest.Bus(
                    hub = busSocketOf(app.device)?.path ?: bus.port.toString(),
                    peers = LaunchTopology.deviceMates(topology, app).map { it.apk },
                    sdcard = sdcards.getValue(app.device),
                    // Every app's components in its one simulator: another app's are reached there.
                    oneProcess = "--one-process" in args,
                    world = withWorld,
                  )
                  .properties() +
                (if (withWorld) hostBarProperties else emptyMap()) +
                // What the device's lazy apps told when they last ran: their labels and icons.
                (if (appDir != null && topology.any { it.device == app.device && it.lazy })
                  mapOf(DEVICE_INDEX_PROPERTY to appDir.indexFile.path)
                else emptyMap()),
          )
      }
      return own
    }
    val emit = { line: String ->
      screens.follow(line)
      output(line)
    }
    val supervisors =
      topology.indices
        .filter { !topology[it].lazy }
        .map { i ->
          names[i] to
            if (topology[i].device in apksimDevices) {
              superviseApksim(
                names[i],
                topology[i],
                options,
                emit,
                dataLayer =
                  dataLayer
                    ?.takeIf { apksimOnHub }
                    ?.let { DataLayerNode(it.port, topology[i].device) },
              )
            } else {
              supervise(
                names[i],
                if (i == 0) first else conversionOf(topology[i].apk),
                optionsOf(topology[i]),
                emit,
              )
            }
        }
    val onDemand =
      topology.indices
        .filter { topology[it].lazy }
        .associate { i ->
          names[i] to
            {
              System.err.println("compose-preview android-simulator: starting ${packages[i]}")
              supervise(
                names[i],
                conversionOf(topology[i].apk),
                optionsOf(topology[i]).copy(onDemand = true),
                emit,
              )
            }
        }
    onPrimary(supervisors.first().second)
    val paired =
      PairedLaunch(
        supervisors,
        control = options.control,
        aliases = screens.aliases,
        // The first device's screen, whichever of its apps shows.
        primary = primaryDevice.takeIf { it in screens.aliases } ?: names.first(),
        input = input,
        output = output,
        onDemand = onDemand,
        onDemandEnded = { name ->
          val i = names.indexOf(name)
          if (i >= 0) buses[topology[i].device]?.abandon(packages[i])
        },
      )
    session = paired
    val exit = paired.run()
    dataLayer?.close()
    hostBars.values.forEach { it.close() }
    worlds.values.forEach { it.close() }
    buses.values.forEach { it.close() }
    sdcards.values.forEach { it.deleteRecursively() }
    processData.values.forEach { it.deleteRecursively() }
    return exit
  }

  /**
   * [app]'s device on `--backend <device>=apksim`: `android-simulator apksim-bridge`, which runs
   * the APK in the Android CLI's `android apksim` and speaks the control channel, under a
   * supervisor as a simulator JVM is. Its data lives in a named apksim instance: a launch starts it
   * `--fresh`, as a simulator starts with no data, and so does a `restart` that clears data; one
   * that keeps it (the supervisor's restore property is set once the bridge answered its
   * `snapshotData`) starts the same instance as it was.
   */
  /**
   * [app]'s apksim profile, from its device's form factor as a simulator device gets it
   * (`deviceOptions`): a watch is a watch, else the device name's hint, else the APK's. One apksim
   * has no profile for is refused.
   */
  private fun apksimProfileOf(app: LaunchTopology.App): String =
    LaunchTopology.apksimProfile(
      if (LaunchTopology.isWatch(app.device)) ApkFormFactor.WEAR
      else LaunchTopology.formFactorHint(app.device) ?: ApkFormFactor.detect(app.apk),
    )

  private fun superviseApksim(
    name: String,
    app: LaunchTopology.App,
    options: Options,
    emit: (String) -> Unit,
    /** The device's node on the launch's Data Layer hub (`--experimental`; ApksimPeer). */
    dataLayer: DataLayerNode? = null,
  ): SimulatorSupervisor {
    val launcher = DesktopCommand.launcherScript()?.path ?: "android-simulator"
    // This session's own: another session's device of the same name has its own data. Kept
    // across restarts, and removed when this JVM ends.
    val profile = apksimProfileOf(app)
    val instance = ApksimCli.uniqueInstance("android-simulator-$name")
    Runtime.getRuntime().addShutdownHook(Thread { ApksimCli.removeInstance(instance) })
    val command = { launch: SimulatorSupervisor.Launch ->
      buildList {
        addAll(listOf(launcher, "apksim-bridge", app.apk.absolutePath))
        addAll(listOf("--instance", instance))
        addAll(listOf("--profile", profile))
        val restoring = launch.properties[SimulatorSupervisor.RESTORE_PROPERTY]?.let(::File)
        if (!ApksimBridge.keepsInstanceData(restoring, instance)) add("--fresh")
        if (!options.headless) add("--window")
        dataLayer?.let {
          addAll(ApksimPeer.bridgeFlags(it.hubPort.toString(), it.nodeId, it.displayName))
        }
      }
    }
    val initial = SimulatorSupervisor.Launch(app.apk, emptyList())
    System.err.println(
      "compose-preview android-simulator: $name: ${command(initial).joinToString(" ")}",
    )
    return SimulatorSupervisor(
      device = name,
      initial = initial,
      command = command,
      emit = emit,
      log = PairedLaunch::log,
      control = options.control,
      restores = false,
    )
  }

  /**
   * `--apps <dir> --index`: runs each of [appDir]'s apps not yet learned, one at a time, on a
   * device bus of its own with nothing started, until it tells its label and icons (or
   * [INDEX_TIMEOUT_S] passes), and keeps them in the index. 0 when every app with a launcher
   * activity is learned.
   */
  private fun indexApps(
    appDir: AppDirectory,
    options: Options,
    conversionOf: (File) -> Conversion,
    supervise: (String, Conversion, Options, (String) -> Unit) -> SimulatorSupervisor,
  ): Int {
    val todo = appDir.apps().filter { it.label == null && it.launchers.isNotEmpty() }
    System.err.println(
      "compose-preview android-simulator: indexing ${todo.size} of ${appDir.apps().size} apps in ${appDir.dir}",
    )
    var missed = 0
    for (app in todo) {
      val learned = java.util.concurrent.CompletableFuture<Unit>()
      val hub =
        DataLayerHub(
            onFrame = { frame ->
              learnFrom(appDir, frame)
              if (
                (frame["from"] as? JsonPrimitive)?.contentOrNull == app.packageName &&
                  (frame["event"] as? JsonPrimitive)?.contentOrNull == "label"
              ) {
                learned.complete(Unit)
              }
            },
          )
          .start()
      val own =
        options.copy(
          noLaunch = true,
          launcher = false,
          headless = true,
          control = false,
          widgets = emptyList(),
          properties =
            options.properties - HOME_PROPERTY +
              LaunchManifest.Bus(hub.port.toString()).properties(),
        )
      val supervisor = supervise(app.packageName, conversionOf(appDir.apk(app)), own) {}
      supervisor.start()
      val ok = runCatching {
        learned.get(INDEX_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
      }
        .isSuccess
      supervisor.destroy()
      hub.close()
      val label = appDir.apps().firstOrNull { it.packageName == app.packageName }?.label
      if (ok) {
        System.err.println("compose-preview android-simulator: indexed ${app.packageName}: $label")
      } else {
        missed++
        System.err.println(
          "compose-preview android-simulator: ${app.packageName} told no label within ${INDEX_TIMEOUT_S}s",
        )
      }
    }
    return if (missed == 0) 0 else 1
  }

  /**
   * A device bus frame [appDir]'s index learns from: an app's `label` broadcast, its label and
   * launcher icons as it draws them.
   */
  private fun learnFrom(appDir: AppDirectory, frame: JsonObject) {
    fun str(o: JsonObject?, key: String) = (o?.get(key) as? JsonPrimitive)?.contentOrNull
    if (str(frame, "type") != "broadcast" || str(frame, "event") != "label") return
    val from = str(frame, "from") ?: return
    val body = frame["body"] as? JsonObject
    val icons =
      (body?.get("icons") as? JsonObject)
        ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
        ?.toMap()
        .orEmpty()
    val texts =
      (body?.get("texts") as? JsonObject)
        ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
        ?.toMap()
        .orEmpty()
    appDir.learn(from, str(body, "label"), icons, texts)
  }

  /** An APK's converted classes, and what getting them cost: a cache hit, or a conversion. */
  /**
   * The bundle command's work: [apk] (the launch's, split sets merged) converted through the cache
   * as a launch converts it, then written to [out] with what a launch reads from its dex, and the
   * [stamps] (converter, platform, shared libraries) a simulator checks before running it.
   */
  private fun writeBundle(
    apk: File,
    out: File,
    source: File,
    conversionOf: (File) -> Conversion,
    stamps: Triple<String, String, String>,
  ) {
    if (SimulatorBundle.ownerOf(apk) != null) fail("${source.name} is a bundle already")
    val target =
      if (out.name.endsWith(SimulatorBundle.EXTENSION)) out
      else File(out.path + SimulatorBundle.EXTENSION)
    val conversion = conversionOf(apk)
    val (converter, platform, relocation) = stamps
    val manifest =
      SimulatorBundle.Manifest(
        packageName =
          ApkFormFactor.packageOf(apk) ?: fail("cannot read the package of ${source.name}"),
        source = source.name,
        sourceSha256 = ApkConversionCache.rememberedSha256(apk),
        converter = converter,
        platform = platform,
        relocation = relocation,
        relocated = conversion.relocated,
        formFactor = ApkFormFactor.encode(ApkFormFactor.inspect(apk)),
        conversion = conversion.entry.summary,
      )
    val bundle = runCatching {
      SimulatorBundle.write(target, apk, conversion.entry.classesJar, manifest)
    }
      .getOrElse { fail("cannot write the bundle $target: ${it.message}") }
    val bytes = bundle.dir.walk().filter { it.isFile }.sumOf { it.length() }
    System.err.println(
      "compose-preview android-simulator: ${source.name} bundled for $platform into ${bundle.dir} " +
        "(${bytes / 1024} KB; it runs only on this simulator)",
    )
    println(
      kotlinx.serialization.json
        .buildJsonObject {
          put("bundle", bundle.dir.absolutePath)
          put("package", manifest.packageName)
          put("platform", platform)
          put("bytes", bytes)
        }
        .toString(),
    )
  }

  internal data class Conversion(
    val apk: File,
    /**
     * The cache entry, whose [ApkConversionCache.Entry.classesJar] is the jar the app runs from.
     */
    val entry: ApkConversionCache.Entry,
    val ms: Long,
    /** The converted classes before relocation: the converter's input for a test APK's lookups. */
    val baseJar: File = entry.classesJar,
    /** The packages of the app's that run from its own copy ([LibraryRelocations]). */
    val relocated: List<String> = emptyList(),
  ) {
    /** Nothing was converted ahead: the simulator translates [apk]'s dex as its classes load. */
    val translatedAsLoaded: Boolean
      get() = entry.classesJar == apk

    fun toJson(): JsonObject = buildJsonObject {
      put("apk", apk.path)
      put("cached", entry.cached)
      put("ms", ms)
      put("classesJar", entry.classesJar.path)
      if (relocated.isNotEmpty()) {
        put(
          "relocated",
          kotlinx.serialization.json.JsonArray(
            relocated.map { JsonPrimitive(it.replace('/', '.')) },
          ),
        )
      }
      runCatching { Json.parseToJsonElement(entry.summary) }.getOrNull()?.let { put("summary", it) }
    }

    /** The control channel's `conversion` event, sent before the simulator starts. */
    fun event(): JsonObject = JsonObject(mapOf("event" to JsonPrimitive("conversion")) + toJson())
  }

  /**
   * A simulator's node of the simulated Wearable Data Layer: paired through the hub on [hubPort],
   * or with the control channel as every peer ([agent]).
   */
  data class DataLayerNode(val hubPort: Int, val device: String, val agent: Boolean = false) {
    val nodeId: String
      get() = "$device-sim"

    val displayName: String
      get() = "Simulated ${device.replaceFirstChar { it.uppercase() }}"
  }

  /** How the network inspector treats the app's OkHttp 5 ([Options.inspectNetwork]). */
  enum class NetworkInspection {
    /** OkHttp is not rewritten (`--no-inspect-network`). */
    OFF,
    /** Hooked, recording only once asked (the default). */
    READY,
    /** Hooked and recording from launch (`--inspect-network`). */
    RECORD,
  }

  /** Simulator settings that become system properties of the launched JVM. */
  data class Options(
    val sdk: Int,
    val qualifiers: String,
    /**
     * [ApkFormFactor.id]; `info` reports it. A display with the `round` qualifier is drawn round.
     */
    val formFactor: String = ApkFormFactor.PHONE.id,
    /** Wear OS 7.1 Canary global system status bar (`--global-status-bar`, API 37.2). */
    val globalStatusBar: Boolean = false,
    /** The activity to start instead of the launcher: a Glimmer app's projected activity. */
    val launchActivity: String? = null,
    /**
     * Connect a pair of AI glasses (a projected display) to the phone: a glasses app's phone half.
     */
    val projectedGlasses: Boolean = false,
    val fontScale: String?,
    val headless: Boolean,
    val control: Boolean,
    val installProviders: Boolean,
    /** Draw the control channel's taps, swipes and commands over the window. */
    val showAgent: Boolean = true,
    /**
     * Runtime findings rules to turn on (`--findings`, comma-separated selectors: `all`, a group
     * such as `a11y`, or a rule id); none when null. Off by default.
     */
    val findings: String? = null,
    /** Findings rules to leave off even when [findings] selects them (`--findings-ignore`). */
    val findingsIgnore: String? = null,
    /**
     * How long app code may keep the main loop from turning before an ANR is reported
     * (`--anr-timeout`, here in milliseconds); 0 never reports one, null is the simulator's 5 s.
     */
    val anrTimeoutMs: Long? = null,
    /** Start with the simulated screen reader enabled (`--screen-reader`). */
    val screenReader: Boolean = false,
    /** Seed marked canary data and enable privacy/egress auditing (`--privacy-canaries`). */
    val privacyCanaries: Boolean = false,
    /** Developer options' "Don't keep activities" from launch (`--dont-keep-activities`). */
    val dontKeepActivities: Boolean = false,
    /**
     * Check destroyed activities and analyse retained ones without being asked (`--detect-leaks`).
     */
    val detectLeaks: Boolean = false,
    /** StrictMode on the app's main thread and VM from launch (`--strict-mode`). */
    val strictMode: Boolean = false,
    /** The network inspector's exchanges in logcat at this level (`--log-network <level>`). */
    val logNetwork: String? = null,
    /** The network inspector: whether OkHttp 5 is hooked, and whether it records from launch. */
    val inspectNetwork: NetworkInspection = NetworkInspection.READY,
    /** HAR 1.2 file replayed by the OkHttp 5 hook from launch (`--network-replay <file.har>`). */
    val networkReplay: String? = null,
    /** What an unmatched request does in replay mode: `fail`, `pass`, or `error`. */
    val networkReplayMiss: String? = null,
    /** A Wireshark capture (pcapng) of the app's connections from launch (`--pcap <file>`). */
    val pcap: String? = null,
    /** Set for each simulator of `--pair`: the hub both connect to. */
    val dataLayer: DataLayerNode? = null,
    /** A device preset ([DEVICES]) sizing the display in place of [qualifiers]. */
    val device: String? = null,
    /** [NETWORK_MODES], comma-separated (`cellular,airplane`); Wi-Fi when null. */
    val network: String? = null,
    /** Default startup location (`Mountain View` when null): a city name, `lat,lng`, or `none`. */
    val location: String? = null,
    /** One of [IMAGE_PROFILES]; `google_apis_playstore` when null. */
    val image: String? = null,
    /** One of [PLAY_SERVICES_STATES]; derived from [image] when null. */
    val playServices: String? = null,
    /**
     * One of [WEAR_COMPANIONS]: the phone's Wear OS companion app. When null, none for a phone
     * launched alone and `pixel` for one paired with a watch (`WearCompanionApp` decides).
     */
    val wearCompanion: String? = null,
    /** Plugin IDs disabled via `--disable-plugin` (`composeai.simulator.disablePlugins`). */
    val disablePlugins: List<String> = emptyList(),
    /** The merged `--state` files as one JSON document (see [StateFiles]); none when null. */
    val state: String? = null,
    /**
     * The `--app` device this JVM is (its `devices:` state section); else from [dataLayer] or the
     * form factor.
     */
    val stateDevice: String? = null,
    /** Serialized `--firebase-emulator` spec passed to `:simulator-firebase-emulator`. */
    val firebaseEmulator: String? = null,
    /** Optional `--firebase-project` ID override passed to `:simulator-firebase-emulator`. */
    val firebaseProject: String? = null,
    /** `--firebase-live`: the app may reach the real Firebase. */
    val firebaseLive: Boolean = false,
    /** `Build.FINGERPRINT`, in place of Robolectric's `robolectric`. */
    val fingerprint: String? = null,
    /** `Build.MODEL`, in place of Robolectric's `robolectric`. */
    val model: String? = null,
    /** The simulator JVM's `-Xmx` (each one, with `--pair`); the JVM's default when null. */
    val maxHeap: String? = null,
    /**
     * Secondary displays connected at launch (`--display`, repeatable), each a size in dp with
     * options: `1280x720@xhdpi,name=TV,type=external`.
     */
    val displays: List<String> = emptyList(),
    /**
     * A system UI under the app (`--launcher`): on a Wear app the watch face, launcher,
     * notification stream and tiles carousel; on any other a home screen with HOME, icons,
     * shortcuts and app widgets.
     */
    val launcher: Boolean = false,
    /** Widget providers placed on the home screen at launch (`--widget`, repeatable). */
    val widgets: List<String> = emptyList(),
    /**
     * Tiles and Wear Widgets (service class names) in the watch's carousel at launch (`--tile`).
     */
    val tiles: List<String> = emptyList(),
    /**
     * Watch face (androidx service class, component, declarative watchFaceId, or WFF package)
     * active at launch (`--watchface`).
     */
    val watchface: String? = null,
    /** Resource-only Watch Face Format APKs installed alongside DWF runtime (`--dwf-runtime`). */
    val wffApks: List<File> = emptyList(),
    /** A JDWP agent in the simulator JVM (`--debug`), so a debugger attaches to the app. */
    val debug: Debug? = null,
    /** Extra simulator JVM options, from [JVM_OPTIONS_ENV] (`-Xlog:…` while profiling a launch). */
    val jvmOptions: List<String> = emptyList(),
    /**
     * The simulator JVM's `java.library.path`, when set: host builds of the APK's native libraries
     * ([HostNativesProvision]) ahead of the JVM's own. Before [jvmOptions], so a user's own
     * `-Djava.library.path` wins.
     */
    val libraryPath: List<String> = emptyList(),
    /**
     * An app of `--apps` started when needed: its session ends with its simulator, so the next need
     * starts it again, whatever else would keep a session waiting.
     */
    val onDemand: Boolean = false,
    /** Further system properties: a restarted simulator's data to restore, its launch time. */
    val properties: Map<String, String> = emptyMap(),
    /**
     * Boot as a device: the APK is installed but not started (`android-simulator` with no APK, the
     * system package; `--adb`, whatever is installed), so the system UI is what shows.
     */
    val noLaunch: Boolean = false,
  )

  /**
   * `--debug`: the simulator JVM's JDWP agent on 127.0.0.1:[port]; [suspend]
   * (`--wait-for-debugger`) stops it before `main` until a debugger attaches and resumes it.
   */
  data class Debug(val port: Int, val suspend: Boolean)

  /** `--debug`, `--debug-port <n>` and `--wait-for-debugger`, each implying the first. */
  internal fun debugOptions(args: List<String>): Debug? {
    val port =
      args.flagValue("--debug-port")?.let {
        it.toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: fail("--debug-port takes a port")
      }
    val suspend = "--wait-for-debugger" in args
    if ("--debug" !in args && port == null && !suspend) return null
    return Debug(port ?: Jdwp.freePort(), suspend)
  }

  /** The distribution's stand-ins for the bionic route, built by `:simulator-cli:stageBionic`. */
  private fun bionicSidecar(): File? =
    SimulatorRuntimeSupport.locateSidecarDir(BionicLibraries.SIDECAR)

  /** What [hostNatives] adds to a simulator's command line. */
  data class HostNatives(val libraryPath: List<String>, val properties: Map<String, String>)

  /**
   * The simulator's `java.library.path` and system properties for [apk] under [options]: the host
   * builds of the native libraries it carries ([HostNativesProvision]) ahead of the JVM's default,
   * or nothing when it needs none or they could not be provisioned.
   */
  private fun hostNatives(apk: File, options: Options): HostNatives {
    // A user's own library path wins anyway (it comes later on the command line): fetch nothing.
    if (options.jvmOptions.any { it.startsWith("-Djava.library.path=") }) {
      return HostNatives(emptyList(), emptyMap())
    }
    // A React Native APK's own libraries as they are, in the ELF loader.
    ElfLoader.reactNativeLoaderFor(
        apk,
        bundled = { SimulatorRuntimeSupport.locateSidecarDir(ElfLoader.SIDECAR) },
      )
      ?.let { loader ->
        ElfLoader.prepare(
          apk,
          loader,
          HostNativesProvision.cacheRoot(),
          standIns = bionicSidecar(),
        )
      }
      ?.let { dir ->
        return HostNatives(emptyList(), ElfLoader.properties(dir))
      }
    // A React Native APK's own x86_64 libraries, readied for glibc, in place of host builds.
    BionicLibraries.standInsFor(apk, bundled = ::bionicSidecar)?.let { standIns ->
      val dir =
        BionicLibraries.prepare(apk, standIns, HostNativesProvision.cacheRoot()) ?: return@let
      return HostNatives(
        withJvmLibraryPath(listOf(dir), System.getProperty("java.library.path")),
        BionicLibraries.properties(dir),
      )
    }
    val fetcher = HostNativesProvision.fetcherFor(environment.httpClientFactory)
    val resolved =
      HostNativesProvision.resolve(
        apk = apk,
        sdk = options.sdk,
        fetcher = fetcher,
        noNetwork = environment.isOffline(),
        ownJna =
          ElfLoader.runsJna(
            apk,
            bundled = { SimulatorRuntimeSupport.locateSidecarDir(ElfLoader.SIDECAR) },
          ),
      )
    // A Flutter app's engine: the shim named libflutter.so, over Flutter's Linux embedder engine.
    val flutter =
      FlutterHostEngine.prepare(
        apk,
        HostNativesProvision.cacheRoot(),
        fetcher,
        noNetwork = environment.isOffline(),
      )
    // Never Flutter's Android engine, which needs the device's GPU drivers (libGLESv2): it runs as
    // the host engine above or not at all, as --blockers then says.
    val engine =
      if (FlutterHostEngine.isFlutter(apk)) setOf(FlutterHostEngine.LIBRARY) else emptySet()
    // The APK's other libraries (its own C or C++), as they are, in the ELF loader; without it, its
    // x86_64 ones, readied for glibc beside the host builds.
    val elf =
      ElfLoader.loaderFor(
          apk,
          bundled = { SimulatorRuntimeSupport.locateSidecarDir(ElfLoader.SIDECAR) },
        )
        ?.let { loader ->
          ElfLoader.prepare(
            apk,
            loader,
            HostNativesProvision.cacheRoot(),
            skip = resolved.served,
            exclude = engine,
            standIns = bionicSidecar(),
          )
        }
    val rest =
      if (elf != null) null
      else
        BionicLibraries.standInsForRest(bundled = ::bionicSidecar)?.let { standIns ->
          BionicLibraries.prepare(
            apk,
            standIns,
            HostNativesProvision.cacheRoot(),
            skip = resolved.served + engine,
          )
        }
    val dirs = listOfNotNull(flutter?.shimDir) + resolved.dirs + listOfNotNull(rest)
    if (dirs.isEmpty() && elf == null) return HostNatives(emptyList(), emptyMap())
    var properties = resolved.properties
    if (elf != null) properties = properties + ElfLoader.properties(elf)
    if (rest != null) {
      properties =
        ee.schimke.composeai.simulator.launch.HostNatives.joinProperties(
          properties,
          BionicLibraries.properties(rest),
        )
    }
    if (flutter != null) {
      properties = properties + (FlutterHostEngine.PROPERTY to flutter.engineDir.absolutePath)
    }
    return HostNatives(
      if (dirs.isEmpty()) emptyList()
      else withJvmLibraryPath(dirs, System.getProperty("java.library.path")),
      properties,
    )
  }

  private fun convert(
    java: SimulatorJava.Java,
    converterJars: List<File>,
    apk: File,
    out: File,
    androidJar: File,
    previous: File?,
    context: List<File> = emptyList(),
    provided: List<File> = emptyList(),
    processBuilder: (List<String>) -> ProcessBuilder = { ProcessBuilder(it) },
  ): String =
    ApkConverter.convert(
      java.binary,
      converterJars,
      apk,
      out,
      androidJar,
      previous,
      context,
      provided,
      processBuilder = processBuilder,
      onRetry = { heap, next ->
        System.err.println(
          "compose-preview android-simulator: the converter ran out of its $heap heap; retrying with $next",
        )
      },
    )

  /**
   * Robolectric's system properties for an online launch: SDK [sdk]'s `android-all` provisioned
   * into [RobolectricDepsProvision.defaultDir] (from Robolectric's own Maven-local copy when it has
   * one) and Robolectric pointed there offline.
   *
   * Left to itself, Robolectric's `MavenDependencyResolver` fetches under one lock for every
   * artifact on the host, `~/.robolectric-download-lock`: held for a whole download, so a launch
   * whose jar is already there waits behind another's 200 MB fetch, with no network timeout; and
   * deleted on release, so with three or more JVMs (`--pair`, several agents) two end up holding it
   * at once. Provisioning here takes a lock per artifact once, before any simulator JVM starts.
   * When it cannot, the launch goes on online as before, and says why.
   */
  private fun provisionAndroidAll(robolectricJars: List<File>, sdk: Int): Map<String, String> =
    try {
      environment.provisionAndroidAll(robolectricJars, sdk)
    } catch (e: Exception) {
      System.err.println(
        "compose-preview android-simulator: could not provision android-all for SDK $sdk ($e); " +
          "Robolectric will fetch it",
      )
      emptyMap()
    }

  private fun sidecar(name: String): List<File> =
    SimulatorRuntimeSupport.locateSidecarJars(name).ifEmpty {
      fail(
        "this CLI install has no `$name/`, which `android-simulator` runs from. Looked in " +
          SimulatorRuntimeSupport.sidecarSearchDescription(name),
      )
    }

  /**
   * `--shards N`: [count] simulators, each running its share of the tests, at once; their reports
   * merged into [json] and [report]. Returns 0 when every test of every shard passed.
   */
  private fun runShards(
    count: Int,
    json: String?,
    report: String?,
    verbose: Boolean,
    pool: Boolean,
    command: (index: Int, dir: File) -> List<String>,
  ): Int {
    val dir = java.nio.file.Files.createTempDirectory("compose-preview-shards").toFile()
    try {
      val commands = (0 until count).map { command(it, dir) }
      if (verbose) {
        commands.forEach {
          System.err.println("compose-preview android-simulator: ${it.joinToString(" ")}")
        }
      }
      val start = System.nanoTime()
      val exits = InstrumentationShards.run(commands, out = System.err::println, pool = pool)
      val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
      val merged =
        InstrumentationShards.merge(
          (0 until count).map { InstrumentationShards.shardJson(dir, it) },
          exits,
          millis,
        )
      json?.let { File(it).absoluteFile.apply { parentFile?.mkdirs() }.writeText("$merged\n") }
      report?.let {
        File(it)
          .absoluteFile
          .apply { parentFile?.mkdirs() }
          .writeText(InstrumentationShards.xml(merged))
      }
      System.err.println("\n" + InstrumentationShards.summary(merged, exits))
      return if (InstrumentationShards.passed(merged, exits)) 0 else 1
    } finally {
      dir.deleteRecursively()
    }
  }

  /**
   * An `--instrument` run that could not start its tests: `{"tests":0,…,"error":…}` in [json] (the
   * `--test-json` path, if any), as the simulator writes when it fails before the first test, so a
   * harness reading only the report still learns why there are no results.
   */
  private fun writeInstrumentError(json: String?, reason: String) {
    if (json == null) return
    runCatching {
      File(json)
        .absoluteFile
        .apply { parentFile?.mkdirs() }
        .writeText(
          kotlinx.serialization.json
            .buildJsonObject {
              put("tests", 0)
              put("passed", 0)
              put("failed", 0)
              put("skipped", 0)
              put("error", reason)
              put("cases", kotlinx.serialization.json.JsonArray(emptyList()))
            }
            .toString() + "\n",
        )
    }
  }

  /** `InstrumentationRun`'s properties, when [testApk] is given. */
  private fun instrumentProperties(
    testApk: File?,
    testClasses: File?,
    tests: String?,
    report: String?,
    json: String?,
    coverageOut: String? = null,
    additionalOutputDir: String? = null,
  ): Map<String, String> = buildMap {
    if (testApk == null || testClasses == null) return@buildMap
    put("composeai.simulator.instrument", testClasses.path)
    put("composeai.simulator.instrument.apk", testApk.path)
    tests?.let { put("composeai.simulator.instrument.tests", it) }
    report?.let { put("composeai.simulator.instrument.report", File(it).absolutePath) }
    json?.let { put("composeai.simulator.instrument.json", File(it).absolutePath) }
    coverageOut?.let { put("composeai.simulator.instrument.coverageDir", File(it).absolutePath) }
    additionalOutputDir?.let {
      put("composeai.simulator.instrument.additionalOutputDir", File(it).absolutePath)
    }
  }

  /** `--project`: the app's Gradle build, for `reload` and `--live`. */
  private fun liveReload(moduleArg: String? = args.flagValue("--module")): LiveReload? {
    // --android-test uses the project for one test run (ProjectTests), not a reloading session.
    if ("--android-test" in args) return null
    val project = args.flagValue("--project")?.let { File(it).absoluteFile } ?: return null
    if (!File(project, "settings.gradle.kts").isFile && !File(project, "settings.gradle").isFile) {
      fail("--project $project is not a Gradle build (no settings.gradle(.kts))")
    }
    val module = (moduleArg ?: "app").let { if (it.startsWith(":")) it else ":$it" }
    val workDir = java.nio.file.Files.createTempDirectory("compose-preview-live").toFile()
    Runtime.getRuntime().addShutdownHook(Thread { workDir.deleteRecursively() })
    lateinit var live: LiveReload
    // The warm compiler serves `reload`, which an --adb device (built once) never sends.
    val warm =
      if ("--no-warm-compile" in args || "--adb" in args) null
      else
        WarmCompiler(
          projectDir = project,
          workDir = File(workDir, "warm"),
          log = { System.err.println(it) },
          sourceDirs = { live.sourceDirs() },
        )
    live =
      LiveReload(
        projectDir = project,
        module = module,
        variant = args.flagValue("--variant") ?: "debug",
        gradleArguments = args.flagValuesAll("--gradle-arg"),
        workDir = workDir,
        log = { System.err.println(it) },
        warm = warm,
      )
    return live
  }

  /**
   * `--project <dir> --android-test`: the module's tests, from a base and the compiler's output.
   */
  private fun projectTests(): ProjectTests {
    val project = args.flagValue("--project")!!.let { File(it).absoluteFile }
    if (!File(project, "settings.gradle.kts").isFile && !File(project, "settings.gradle").isFile) {
      fail("--project $project is not a Gradle build (no settings.gradle(.kts))")
    }
    val module =
      (args.flagValue("--module") ?: "app").let { if (it.startsWith(":")) it else ":$it" }
    val variant = args.flagValue("--variant") ?: "debug"
    return ProjectTests(
      projectDir = project,
      module = module,
      variant = variant,
      gradleArguments = args.flagValuesAll("--gradle-arg"),
      stateDir = ProjectTests.stateDir(composeAiCacheDir("simulator"), project, module, variant),
      log = { System.err.println(it) },
      warmCompile = "--no-warm-compile" !in args,
    )
  }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

  private fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

  private fun fail(message: String): Nothing {
    System.err.println("compose-preview android-simulator: $message")
    exitProcess(1)
  }

  companion object {
    /** `--still`'s defaults: 360 px across, once a minute. */
    private const val STILL_SIZE = 360
    private const val STILL_EVERY_S = 60
    /** The screensaver's watch display, in points: drawn sharp on most screens' shorter side. */
    private const val SCREENSAVER_SIZE = 720
    /** A screensaver is not looked at closely: the live face for a minute, then ambient. */
    private const val SCREENSAVER_AMBIENT_AFTER_S = 60
    /** The desk clock's place and size, kept in the face's profile. */
    private const val DESK_CLOCK_STATE = "desk-clock.json"
    /** Its face style's choices, kept in the face's profile. */
    private const val DESK_CLOCK_STYLE = "desk-clock-style.json"
    /** Its complication slots' choices, kept in the face's profile. */
    private const val DESK_CLOCK_COMPLICATIONS = "desk-clock-complications.json"
    /**
     * Another Open-Meteo (a mirror, a self-hosted one, a test's stub) for the desk clock's weather.
     */
    private const val OPEN_METEO_ENV = "ANDROID_SIMULATOR_OPEN_METEO_URL"
    /** The command's name: `compose-preview android-simulator`. */
    const val NAME = "android-simulator"

    /**
     * The android.jar from the first `local.properties` whose `sdk.dir` has a platform, looked for
     * in and above each of [near] (the `--project`, the APK) and then [cwd], else from
     * `ANDROID_HOME` / `ANDROID_SDK_ROOT`. The app's build comes first: a caller such as the MCP
     * server may run this from outside it. A `sdk.dir` with no platform hides neither.
     */
    internal fun androidJar(
      near: List<File>,
      cwd: File = File(System.getProperty("user.dir") ?: "."),
      env: (String) -> String? = { System.getenv(it) },
      defaults: List<File> = defaultSdkRoots(env),
    ): File? =
      (near + cwd)
        .mapNotNull { localPropertiesAbove(it) }
        .distinctBy { it.absoluteFile }
        .firstNotNullOfOrNull { SimulatorRuntimeSupport.resolveAndroidJar(it, env = { null }) }
        ?: SimulatorRuntimeSupport.resolveAndroidJar(localPropertiesFile = null, env = env)
        ?: defaults.firstNotNullOfOrNull { root ->
          SimulatorRuntimeSupport.resolveAndroidJar(
            localPropertiesFile = null,
            env = { if (it == "ANDROID_HOME") root.path else null },
          )
        }

    /**
     * Where Android Studio puts the SDK when nothing says otherwise, for an installed copy run
     * outside any Android build: `~/Android/Sdk` on Linux, `~/Library/Android/sdk` on macOS,
     * `%LOCALAPPDATA%\Android\Sdk` on Windows.
     */
    internal fun defaultSdkRoots(
      env: (String) -> String? = { System.getenv(it) },
      home: String? = System.getProperty("user.home"),
    ): List<File> =
      listOfNotNull(
        home?.let { File(it, "Android/Sdk") },
        home?.let { File(it, "Library/Android/sdk") },
        env("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { File(it, "Android/Sdk") },
      )

    private fun localPropertiesAbove(from: File): File? {
      var dir: File? = from.absoluteFile.let { if (it.isFile) it.parentFile else it }
      repeat(8) {
        val d = dir ?: return null
        File(d, "local.properties")
          .takeIf { it.isFile }
          ?.let {
            return it
          }
        dir = d.parentFile
      }
      return null
    }

    const val LAUNCH_MAIN = SimulatorJvm.LAUNCH_MAIN

    /** The device's home app's package (`--home`), `DeviceHome.PROPERTY` in the simulator. */
    const val HOME_PROPERTY = "composeai.simulator.device.home"

    /** `--apps`'s index, from which a device's apps preload what its lazy apps last told. */
    const val DEVICE_INDEX_PROPERTY = "composeai.simulator.device.index"

    /** How long `--index` waits for each app to tell its label and icons. */
    const val INDEX_TIMEOUT_S = 180L

    /**
     * Jars whose classes the converter looks types up in after the APK's own (`ApkClassConverter`).
     */
    const val CONVERTER_CONTEXT_PROPERTY = ApkConverter.CONTEXT_PROPERTY

    /** `:simulator-host`'s `ApkClassConverter.PROVIDED_PROPERTY`. */
    const val CONVERTER_PROVIDED_PROPERTY = ApkConverter.PROVIDED_PROPERTY

    /** Whether [jar] has androidx.test classes; remembered per jar ([FileFacts]). */
    fun carriesAndroidxTest(jar: File): Boolean = ApkConverter.carriesAndroidxTest(jar)

    /** The name `:simulator-host`'s jar starts with in `lib-simulator/`. */
    const val SIMULATOR_HOST_JAR = SimulatorJvm.HOST_JAR_PREFIX

    /** The name `:simulator-core`'s jar starts with in `lib-simulator/`. */
    const val SIMULATOR_CORE_JAR = "simulator-core"

    /** The name `:simulator-wear`'s jar starts with in `lib-simulator/`. */
    const val SIMULATOR_WEAR_JAR = "simulator-wear"

    /** How long a reload waits for the simulator to redefine and recompose before restarting. */
    const val HOT_SWAP_TIMEOUT_MS = 30_000L

    /** The most simulators one `--shards` run starts: each is a JVM of up to 2 GB. */
    const val MAX_SHARDS = 16

    /**
     * The lowest API level the simulator runs: Robolectric's simulator turns on real draw
     * traversals, which Robolectric supports from API 33.
     */
    const val SIMULATOR_MIN_SDK = 33

    /** Minimum Android API level for Wear OS 7.1 Canary global status bar (API 37.2). */
    const val GLOBAL_STATUS_BAR_MIN_SDK = 37

    /** The fingerprint an `--instrument` run reports: an emulator image's, not Robolectric's. */
    const val TEST_FINGERPRINT =
      "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.036/10874431:userdebug/dev-keys"

    /** `1`: every `--instrument` run uses the pool, as `--pool` does. */
    const val POOL_ENV = "COMPOSE_PREVIEW_SIMULATOR_POOL"
    const val CONVERTER_MAIN = ApkConverter.MAIN

    /**
     * Whether a launch outlives its app exiting: only with a project and something that can reload
     * it, the control channel's `reload` or `--live`. Otherwise nothing could bring the app back,
     * and the CLI would wait on after its simulator exited.
     */
    fun outlivesExits(project: Boolean, control: Boolean, live: Boolean): Boolean =
      project && (control || live)

    /** Extra options for the simulator JVM, whitespace-separated. */
    const val JVM_OPTIONS_ENV = "COMPOSE_PREVIEW_SIMULATOR_JVM_OPTIONS"

    /** Default startup location when `--location` is omitted (city name, `lat,lng`, or `none`). */
    const val LOCATION_ENV = "COMPOSE_PREVIEW_SIMULATOR_LOCATION"

    /** Default path to DeclarativeWatchFaceRuntime.apk when `--dwf-runtime` is omitted. */
    const val DWF_RUNTIME_ENV = "COMPOSE_PREVIEW_DWF_RUNTIME_APK"

    /** Alternate environment variable name accepted for DeclarativeWatchFaceRuntime.apk. */
    const val DWF_RUNTIME_APK_ENV_ALIAS = "DWF_RUNTIME_APK"

    /** How many changed classes a reload's answer names. */
    private const val MAX_LISTED_CLASSES = 20

    /**
     * Collector settings for every simulator JVM.
     *
     * Android's graphics objects — bitmaps, render nodes, canvases — are small on the Java heap and
     * own native memory that is freed only when the collector finds them unreachable. An app idling
     * on an animated screen allocates them every frame but too little heap to trigger a collection,
     * so native memory grows without bound: Confetti went from 850 MB to 2.3 GB in two idle minutes
     * with 116 MB of live heap, and to 5.4 GB in longer runs whatever its `-Xmx`. A periodic
     * collection, only when none has run for that long, keeps it flat (990 MB).
     */
    val SIMULATOR_JVM_ARGS = SimulatorJvm.JVM_ARGS

    /**
     * The simulator's heap without `--max-heap`: an eighth of the machine, between 768 MB and 2 GB.
     * The JVM's own default, a quarter of the machine, lets G1 grow far past an app's live set
     * (about 120 MB for Confetti and Now in Android) before it collects, and `--pair` runs two.
     */
    fun defaultMaxHeap(physicalMemoryBytes: Long?): String =
      SimulatorJvm.defaultMaxHeap(physicalMemoryBytes)

    private fun physicalMemoryBytes(): Long? =
      (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
          as? com.sun.management.OperatingSystemMXBean)
        ?.totalMemorySize

    /**
     * The converter's heap, then the one it retries with if that runs out. It translates one class
     * at a time, so its live set is the dex files and a header per class: about 260 MB for Home
     * Assistant's 61,000 classes. Without a cap the JVM's default heap, a quarter of the machine,
     * lets G1 grow to twice that before it collects.
     */
    val CONVERTER_HEAPS = ApkConverter.HEAPS

    /** `-XX:+ExitOnOutOfMemoryError`'s exit status. */
    const val OUT_OF_MEMORY_EXIT = ApkConverter.OUT_OF_MEMORY_EXIT

    /** The converter JVM's command line. Pure, for tests. */
    fun converterCommand(
      java: File,
      converterJars: List<File>,
      apk: File,
      out: File,
      androidJar: File,
      heap: String,
      previous: File? = null,
      context: List<File> = emptyList(),
      provided: List<File> = emptyList(),
    ): List<String> =
      ApkConverter.command(
        java,
        converterJars,
        apk,
        out,
        androidJar,
        heap,
        previous,
        context,
        provided,
      )

    /**
     * A phone-shaped display that fits on a laptop screen: Robolectric's window draws one device
     * pixel per screen pixel, so a 420 dpi phone would be 2400 pixels tall.
     */
    val DEFAULT_QUALIFIERS = ApkFormFactor.PHONE.qualifiers

    /** The two simulators of `--pair`, as the control channel's `device` names them. */
    const val PHONE = "phone"
    const val WATCH = "watch"

    internal fun primaryDevice(formFactor: ApkFormFactor): String =
      if (formFactor == ApkFormFactor.WEAR) WATCH else PHONE

    /**
     * The simulator's device presets (`DisplayGeometry.PRESETS` in `:simulator-host`), which the
     * control channel's `device` command switches between at run time.
     */
    /**
     * The bundle verb's arguments as a launch's: `-o` / `--out` becomes `--bundle-out`, which
     * defaults to the APK's name with `.simapp`, in the working directory.
     */
    internal fun bundleCommandLine(args: List<String>): List<String> {
      val rest = mutableListOf<String>()
      var out: String? = null
      var i = 0
      while (i < args.size) {
        when (val arg = args[i]) {
          "-o",
          "--out" -> {
            out = args.getOrNull(i + 1) ?: throw IllegalArgumentException("$arg takes a directory")
            i += 2
          }
          else -> {
            rest += arg
            i++
          }
        }
      }
      val source = firstSimulatorPositional(rest)
      val target =
        out ?: source?.let { File(it).name.substringBeforeLast('.') + SimulatorBundle.EXTENSION }
      return if (target == null) rest else rest + listOf("--bundle-out", target)
    }

    val DEVICES = listOf("phone", "foldable", "foldable-folded", "tablet", "desktop")

    /**
     * Robolectric's part of the Maven local repository (`maven.repo.local`, else
     * `~/.m2/repository`), where its resolver looks for `android-all` jars; null when there is
     * none.
     */
    fun robolectricMavenDir(): File? =
      (System.getProperty("maven.repo.local")?.let(::File)
          ?: File(System.getProperty("user.home") ?: ".", ".m2/repository"))
        .resolve("org/robolectric")
        .takeIf { it.isDirectory }

    /** `--sandbox-network`: the shell's proxy, no network at all, or the host's own. */
    val SANDBOX_NETWORKS = listOf("proxy", "none", "host")

    /**
     * What a desktop launch's simulator is told that the runtime warm-up's must not be: where to
     * draw (the shell's frame file), the proxy, its temporary directory.
     */
    val DESKTOP_ONLY_PROPERTIES =
      setOf(
        "robolectric.recordVideo",
        "robolectric.videoPath",
        "composeai.simulator.desktop",
        "composeai.simulator.proxySocket",
        "composeai.simulator.proxyPort",
        "java.io.tmpdir",
      )

    /**
     * Runs [command], the simulator on its own system package (no app), until its session answers a
     * `ping`, which is after Robolectric has set up its sandbox and so copied its native runtime
     * assets; then ends it. True when it got there. (Its `ready` never comes: with no app, no
     * activity stays on screen.)
     */
    fun warmRuntime(command: List<String>, verbose: Boolean, log: File): Boolean {
      val started = System.nanoTime()
      val builder = ProcessBuilder(command).redirectError(log)
      SimulatorSupervisor.DISPLAY_VARIABLES.forEach(builder.environment()::remove)
      val process = builder.start()
      process.outputStream.write("{\"id\":\"warm\",\"cmd\":\"ping\"}\n".toByteArray())
      process.outputStream.flush()
      val ready = java.util.concurrent.CompletableFuture<Boolean>()
      Thread(
          {
            process.inputStream.bufferedReader().useLines { lines ->
              ready.complete(lines.any { it.contains("\"id\":\"warm\"") })
            }
            ready.complete(false)
          },
          "runtime-warm-up",
        )
        .apply { isDaemon = true }
        .start()
      val ok = runCatching { ready.get(WARM_UP_TIMEOUT_S, TimeUnit.SECONDS) }.getOrDefault(false)
      runCatching { process.outputStream.close() }
      if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
      if (verbose) {
        System.err.println(
          "compose-preview android-simulator: warmed the sandbox's runtime assets in " +
            "${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)} ms" +
            if (ok) "" else " (it did not come up; launches copy them each time)",
        )
      }
      return ok
    }

    private const val WARM_UP_TIMEOUT_S = 180L

    /** `:simulator-host`'s `FakeServices.PROPERTY`: `--fake-services`, its sets. */
    const val FAKE_SERVICES_PROPERTY = "composeai.simulator.fakeServices"
    /** `:simulator-host`'s `FakeServices.SETS`. */
    val FAKE_SERVICE_SETS = listOf("unity")

    /** `:simulator-host`'s `ProxyRelay.PROPERTY`. */
    const val PROXY_SOCKET_PROPERTY = SimulatorJvm.PROPERTY_PROXY_SOCKET
    const val PROXY_PORT_PROPERTY = SimulatorJvm.PROPERTY_PROXY_PORT

    /**
     * What `--network` takes (`NetworkModel.Mode` in `:simulator-host`, plus `airplane`), which the
     * control channel's `network` command switches between at run time.
     */
    val NETWORK_MODES =
      listOf(
        "wifi",
        "cellular",
        "ethernet",
        "vpn",
        "captive",
        "bluetooth",
        "wear",
        "offline",
        "airplane",
        "lte",
        "no-wifi",
      )

    /**
     * The display's size in pixels and its density, from Robolectric qualifiers
     * (`w227dp-h227dp-round-watch-xhdpi` is 454×454 at 320 dpi); a phone's default when they name
     * no size.
     */
    /**
     * [qualifiers] sized by Robolectric's `WxH` pixel qualifier in place of their width and height
     * in dp (and any `WxH` they had), which Robolectric then derives from the pixels: a screen that
     * is not a whole number of dp keeps its exact pixels. Robolectric reads qualifiers in Android's
     * order, where the screen dimension comes just before the version, so it goes ahead of a `vN`.
     */
    fun withScreenSize(qualifiers: String, size: String): String {
      val parts =
        qualifiers.split('-').filterNot {
          it.isEmpty() || Regex("""[wh]\d+dp""").matches(it) || Regex("""\d+x\d+""").matches(it)
        }
      val version = parts.indexOfFirst { Regex("""v\d+""").matches(it) }
      val sized = parts.toMutableList()
      if (version >= 0) sized.add(version, size) else sized.add(size)
      return sized.joinToString("-")
    }

    fun displayPixels(qualifiers: String, device: String? = null): Triple<Int, Int, Int> {
      val parts = qualifiers.split('-')
      val launchDpi =
        parts.firstNotNullOfOrNull {
          DENSITIES[it] ?: Regex("""(\d+)dpi""").matchEntire(it)?.groupValues?.get(1)?.toInt()
        } ?: 160
      // A --device preset replaces the size, and the density where it has its own, as
      // `DisplayGeometry.launchQualifiers` in `:simulator-host` does.
      DEVICE_SIZES_DP[device]?.let { (w, h, presetDpi) ->
        val dpi = presetDpi ?: launchDpi
        return Triple(w * dpi / 160, h * dpi / 160, dpi)
      }
      val dpi = launchDpi
      // Robolectric's pixel qualifier (`--screen-size`), which sizes the display exactly.
      parts
        .firstNotNullOfOrNull { Regex("""(\d+)x(\d+)""").matchEntire(it) }
        ?.let {
          return Triple(it.groupValues[1].toInt(), it.groupValues[2].toInt(), dpi)
        }
      val w =
        parts.firstNotNullOfOrNull {
          Regex("""w(\d+)dp""").matchEntire(it)?.groupValues?.get(1)?.toInt()
        } ?: 360
      val h =
        parts.firstNotNullOfOrNull {
          Regex("""h(\d+)dp""").matchEntire(it)?.groupValues?.get(1)?.toInt()
        } ?: 640
      return Triple(w * dpi / 160, h * dpi / 160, dpi)
    }

    /** [DEVICES]' sizes in dp and own density (`DisplayGeometry.PRESETS` in `:simulator-host`). */
    private val DEVICE_SIZES_DP: Map<String?, Triple<Int, Int, Int?>> =
      mapOf(
        "phone" to Triple(411, 891, null),
        "foldable" to Triple(673, 841, null),
        "foldable-folded" to Triple(411, 891, null),
        "tablet" to Triple(1280, 800, null),
        "desktop" to Triple(1920, 1080, 160),
      )

    private val DENSITIES =
      mapOf(
        "ldpi" to 120,
        "mdpi" to 160,
        "tvdpi" to 213,
        "hdpi" to 240,
        "xhdpi" to 320,
        "xxhdpi" to 480,
        "xxxhdpi" to 640,
      )

    /**
     * What `--image` takes (`SystemImageProfile` in `:simulator-core`), mirroring Android Emulator
     * system-image tags (`aosp`, `aosp_atd`, `google_apis`, `google_atd`, `google_apis_playstore`).
     */
    val IMAGE_PROFILES =
      listOf("aosp", "aosp_atd", "google_apis", "google_atd", "google_apis_playstore")

    val IMAGE_PROFILE_ALIASES =
      mapOf(
        "aosp" to "aosp",
        "default" to "aosp",
        "aosp_atd" to "aosp_atd",
        "atd" to "aosp_atd",
        "google_apis" to "google_apis",
        "google" to "google_apis",
        "gms" to "google_apis",
        "google_atd" to "google_atd",
        "atd_google" to "google_atd",
        "google_apis_playstore" to "google_apis_playstore",
        "playstore" to "google_apis_playstore",
        "play" to "google_apis_playstore",
      )

    /**
     * What `--play-services` takes (`PlayServices.State` in `:simulator-host`), which the control
     * channel's `playServices` command switches between at run time.
     */
    val PLAY_SERVICES_STATES = listOf("installed", "none", "outdated", "disabled", "invalid")

    /**
     * What `--wear-companion` takes (`WearCompanionApp.Kind` in `:simulator-wearable`). `wearos`,
     * the older Wear OS app, is accepted but not advertised: it behaves as `samsung`.
     */
    val WEAR_COMPANIONS = listOf("none", "pixel", "samsung", "wearos")

    /** [dirs] ahead of the JVM's default `java.library.path` ([default], possibly empty). */
    fun withJvmLibraryPath(dirs: List<File>, default: String?): List<String> =
      dirs.map { it.path } + default.orEmpty().split(File.pathSeparator).filter { it.isNotEmpty() }

    /** The launched JVM's command line. Pure, for tests. */
    fun simulatorCommand(
      java: File,
      classpath: List<File>,
      apk: File,
      classes: List<File>,
      options: Options,
      robolectricProperties: Map<String, String>,
      robolectricJvmArgs: List<String>,
    ): List<String> {
      val properties =
        SimulatorJvm.baseProperties(options.sdk, options.qualifiers, options.formFactor)
      options.launchActivity?.let { properties["composeai.simulator.launchActivity"] = it }
      if (options.projectedGlasses) properties["composeai.simulator.projectedGlasses"] = "true"
      options.device?.let { properties["composeai.simulator.device"] = it }
      options.network?.let { properties["composeai.simulator.network"] = it }
      options.location?.let { properties[SimulatorJvm.PROPERTY_LOCATION] = it }
      options.image?.let { properties["composeai.simulator.image"] = it }
      options.playServices?.let { properties["composeai.simulator.playServices"] = it }
      options.wearCompanion?.let { properties["composeai.simulator.wearCompanion"] = it }
      if (options.disablePlugins.isNotEmpty()) {
        properties[SimulatorJvm.PROPERTY_DISABLE_PLUGINS] = options.disablePlugins.joinToString(",")
      }
      // The shared sections and this JVM's device's: an --app device, else the form factor's.
      val stateDevice =
        options.stateDevice
          ?: if (options.formFactor == ApkFormFactor.WEAR.id) "watch" else options.formFactor
      StateFiles.forDevice(options.state, stateDevice)?.let {
        properties["composeai.simulator.state"] = it
      }
      options.firebaseEmulator?.let { properties[SimulatorJvm.PROPERTY_FIREBASE_EMULATORS] = it }
      if (options.firebaseLive) properties[SimulatorJvm.PROPERTY_FIREBASE_LIVE] = "true"
      options.firebaseProject?.let { properties["composeai.simulator.firebase.project"] = it }
      options.fontScale?.let { properties["composeai.simulator.fontScale"] = it }
      options.fingerprint?.let { properties["composeai.simulator.fingerprint"] = it }
      options.model?.let { properties["composeai.simulator.model"] = it }
      if (options.control) properties["composeai.simulator.control"] = "stdio"
      if (!options.installProviders) properties["composeai.simulator.skipProviders"] = "true"
      if (!options.showAgent) properties["composeai.simulator.showAgent"] = "false"
      options.findings?.let { properties["composeai.simulator.findings"] = it }
      options.findingsIgnore?.let { properties["composeai.simulator.findingsIgnore"] = it }
      options.anrTimeoutMs?.let { properties["composeai.simulator.anrMs"] = it.toString() }
      if (options.screenReader) properties["composeai.simulator.screenReader"] = "true"
      if (options.privacyCanaries) properties["composeai.simulator.privacyCanaries"] = "true"
      if (options.dontKeepActivities) {
        properties["composeai.simulator.dontKeepActivities"] = "true"
      }
      if (options.detectLeaks) properties["composeai.simulator.detectLeaks"] = "true"
      if (options.strictMode) properties["composeai.simulator.strictMode"] = "true"
      options.logNetwork?.let { properties["composeai.simulator.logNetwork"] = it }
      when (options.inspectNetwork) {
        NetworkInspection.OFF -> properties["composeai.simulator.okhttpHook.enabled"] = "false"
        NetworkInspection.RECORD -> properties["composeai.simulator.inspectNetwork"] = "true"
        NetworkInspection.READY -> {}
      }
      options.networkReplay?.let { properties["composeai.simulator.networkReplay"] = it }
      options.networkReplayMiss?.let { properties["composeai.simulator.networkReplayMiss"] = it }
      options.pcap?.let { properties["composeai.simulator.pcap"] = it }
      if (options.launcher) properties["composeai.simulator.launcher"] = "true"
      if (options.globalStatusBar) properties["composeai.simulator.globalStatusBar"] = "true"
      if (options.noLaunch) properties["composeai.simulator.noLaunch"] = "true"
      if (options.tiles.isNotEmpty()) {
        properties["composeai.simulator.tiles"] = options.tiles.joinToString(",")
      }
      options.watchface?.let { properties["composeai.simulator.watchface"] = it }
      if (options.wffApks.isNotEmpty()) {
        properties["composeai.simulator.wffApks"] =
          options.wffApks.joinToString(File.pathSeparator) { it.path }
      }
      options.dataLayer?.let {
        if (it.agent) properties["composeai.simulator.datalayer.agent"] = "true"
        else properties["composeai.simulator.datalayer.hub"] = it.hubPort.toString()
        properties["composeai.simulator.datalayer.node"] = it.nodeId
        properties["composeai.simulator.datalayer.name"] = it.displayName
      }
      if (options.displays.isNotEmpty()) {
        properties["composeai.simulator.displays"] = options.displays.joinToString(";")
      }
      if (options.launcher) properties["composeai.simulator.launcher"] = "true"
      if (options.widgets.isNotEmpty()) {
        properties["composeai.simulator.widgets"] = options.widgets.joinToString(";")
      }
      properties.putAll(options.properties)
      properties.putAll(robolectricProperties)
      val explicitDexTranslator =
        properties["composeai.simulator.dexTranslator"]
          ?: System.getProperty("composeai.simulator.dexTranslator")
          ?: System.getenv("ANDROID_SIMULATOR_DEX_TRANSLATOR")
      val useApksimDex =
        when {
          explicitDexTranslator.equals("apksim", ignoreCase = true) -> true
          explicitDexTranslator.equals("dex2jar", ignoreCase = true) -> false
          else -> options.sdk == 37 && classes.any { it.absoluteFile == apk.absoluteFile }
        }
      if (useApksimDex) {
        properties["composeai.simulator.dexTranslator"] = "apksim"
        (System.getProperty("composeai.simulator.dexTranslator.computeFrames")
            ?: System.getenv("ANDROID_SIMULATOR_DEX_COMPUTE_FRAMES"))
          ?.let { properties.putIfAbsent("composeai.simulator.dexTranslator.computeFrames", it) }
        (System.getProperty("composeai.simulator.dexTranslator.cacheDir")
            ?: System.getenv("ANDROID_SIMULATOR_DEX_CACHE_DIR"))
          ?.let { properties.putIfAbsent("composeai.simulator.dexTranslator.cacheDir", it) }
        (System.getProperty("composeai.simulator.dexTranslator.pretranslate")
            ?: System.getenv("ANDROID_SIMULATOR_DEX_PRETRANSLATE"))
          ?.let { properties.putIfAbsent("composeai.simulator.dexTranslator.pretranslate", it) }
        classpath
          .firstOrNull { it.name == "android.jar" }
          ?.let { properties.putIfAbsent("composeai.simulator.dexTranslator.androidJar", it.path) }
        val singleShadow =
          properties["composeai.simulator.singleShadowMap"]
            ?: System.getProperty("composeai.simulator.singleShadowMap")
            ?: System.getenv("ANDROID_SIMULATOR_SINGLE_SHADOW_MAP")
        if (singleShadow == null && "composeai.simulator.instrument" !in properties) {
          properties["composeai.simulator.singleShadowMap"] = "true"
        } else if (singleShadow != null) {
          properties.putIfAbsent("composeai.simulator.singleShadowMap", singleShadow)
        }
      }
      (System.getProperty("composeai.simulator.standbyWarmup")
          ?: System.getenv("ANDROID_SIMULATOR_STANDBY_WARMUP"))
        ?.let { properties.putIfAbsent("composeai.simulator.standbyWarmup", it) }
      val debug = options.debug
      return SimulatorJvm.command(
        java = java,
        classpath = classpath,
        apk = apk,
        classes =
          if (useApksimDex) {
            classes.filterNot { it.absoluteFile == apk.absoluteFile }
          } else {
            classes
          },
        robolectricJvmArgs = robolectricJvmArgs,
        properties = properties,
        maxHeap = options.maxHeap,
        libraryPath = options.libraryPath,
        jvmOptions =
          listOfNotNull(debug?.let { Jdwp.agent(it.port, it.suspend) }) + options.jvmOptions,
        headless = options.headless,
      )
    }

    internal fun deviceOptions(
      options: Options,
      topology: List<LaunchTopology.App>,
      primaryDevice: String,
      hasWatch: Boolean,
      pairQualifiers: String?,
      app: LaunchTopology.App,
      inspect: (File) -> ApkFormFactor.Detected = ApkFormFactor::inspect,
    ): Options {
      var own = options
      if (own.debug != null && app != topology.first()) {
        // Each JVM's agent on a port of its own; the first keeps --debug-port.
        own = own.copy(debug = own.debug!!.copy(port = Jdwp.freePort()))
      }
      if (app != topology.first() && SimulatorSupervisor.RESTORE_PROPERTY in own.properties) {
        // --from-snapshot is the first app's data.
        own = own.copy(properties = own.properties - SimulatorSupervisor.RESTORE_PROPERTY)
      }
      if (app.device != topology.first().device && HOME_PROPERTY in own.properties) {
        // The home app (--home) is the first device's: another device keeps its own.
        own = own.copy(properties = own.properties - HOME_PROPERTY)
      }
      val watch = LaunchTopology.isWatch(app.device)
      if (watch && (app.device != primaryDevice || own.formFactor != ApkFormFactor.WEAR.id)) {
        own =
          own.copy(
            qualifiers = pairQualifiers ?: ApkFormFactor.WEAR.qualifiers,
            formFactor = ApkFormFactor.WEAR.id,
            launchActivity = null,
            projectedGlasses = false,
            device = null,
            displays = emptyList(),
            widgets = emptyList(),
          )
      } else if (app.device != primaryDevice && !watch) {
        val firstOnDevice = topology.first { it.device == app.device }
        val detected = inspect(firstOnDevice.apk)
        val targetForm = LaunchTopology.formFactorHint(app.device) ?: detected.formFactor
        own =
          own.copy(
            qualifiers = targetForm.qualifiers,
            formFactor = targetForm.id,
            launchActivity =
              detected.projectedActivity.takeIf { targetForm == ApkFormFactor.GLIMMER },
            projectedGlasses =
              detected.projectedActivity != null && targetForm == ApkFormFactor.PHONE,
            device = null,
            displays = emptyList(),
            widgets = emptyList(),
            globalStatusBar = false,
            tiles = emptyList(),
            watchface = null,
            wffApks = emptyList(),
          )
      } else if (hasWatch && !watch) {
        own =
          own.copy(
            globalStatusBar = false,
            tiles = emptyList(),
            watchface = null,
            wffApks = emptyList(),
          )
      }
      if (watch && own.watchface != null) {
        own = own.copy(launcher = true, noLaunch = true)
      }
      if (watch && topology.any { !LaunchTopology.isWatch(it.device) }) {
        own = own.copy(network = SimulatorJvm.pairedWatchNetwork(own.network))
      }
      // A paired watch puts its app's complication sources and Wear Widgets on its face and in
      // its carousel, as a watch launched alone does.
      if (
        watch &&
          !own.launcher &&
          app.process == null &&
          LaunchTopology.isFirstOnDevice(topology, app) &&
          own.properties["composeai.simulator.autoSurfaces"] != "false" &&
          inspect(app.apk).hasWearSurfaces
      ) {
        own = own.copy(launcher = true)
      }
      if (!LaunchTopology.isFirstOnDevice(topology, app)) {
        own =
          own.copy(
            noLaunch = true,
            displays = emptyList(),
            widgets = emptyList(),
            tiles = emptyList(),
            watchface = null,
            wffApks = emptyList(),
            properties = own.properties + ("composeai.simulator.device.background" to "true"),
          )
      }
      return own
    }

    /**
     * Robolectric's `simulator` jar and the sidecar's Robolectric must be one release: the
     * simulator reaches into Robolectric internals. A mismatch is reported, not fatal, since a
     * patch-level skew usually works.
     */
    fun robolectricMismatch(simulatorJars: List<File>, robolectricJars: List<File>): String? {
      val simulator = versionOf(simulatorJars, "simulator") ?: return null
      val robolectric = versionOf(robolectricJars, "robolectric") ?: return null
      if (simulator == robolectric) return null
      return "Robolectric simulator $simulator runs on the sidecar's Robolectric $robolectric"
    }

    private fun versionOf(jars: List<File>, artifact: String): String? {
      // Sidecar jars carry an ordering prefix: `0109-robolectric-4.17.jar`.
      val pattern = Regex("""^(?:\d+-)?${Regex.escape(artifact)}-(\d[^-]*(?:-[a-z]+-\d+)?)\.jar$""")
      return jars.firstNotNullOfOrNull { pattern.find(it.name)?.groupValues?.get(1) }
    }

    val USAGE =
      """
      compose-preview android-simulator <app.apk> [options]
      compose-preview android-simulator [--form-factor wear] [--adb] [options]
      compose-preview android-simulator dwf-runtime [status|pull|install]
      compose-preview android-simulator desktop [install|uninstall|list|run]
      compose-preview android-simulator open <app.apk> | --register | --unregister
      compose-preview android-simulator bundle <app.apk> [-o app.simapp]
      android-simulator start [--session <name>] [<launch args...>]
      android-simulator cmd [--session <name>] [--device <dev>] <cmd> [--key value ...]
      android-simulator events|logs|stop|sessions [--session <name>]
      android-simulator attach [<name|pid>] | --list
      android-simulator mcp serve            the simulator_* MCP tools on stdio, for agent hosts
      android-simulator shots <manifest>     golden screenshots of an app's screens
      android-simulator self-update [<ver>]  install the newest release over this one

      (`compose-preview launch` is the same command under its original name.)

      Run an APK in Robolectric's simulator: a window showing the app, driven by mouse and
      keyboard (right-click is Back). The APK's dex is converted to JVM classes once and cached
      by content; Robolectric comes from the Android daemon sidecar. With no APK the device
      boots to its system UI alone: the home screen, or on a watch the watch face. Split APKs
      (.apks, .apkm, .xapk, a zip or directory of APKs) are merged into one APK first.

      bundle converts an APK ahead of time into a .simapp directory (its resources, its converted
      classes, no dex), which launches with nothing to convert. A bundle runs only on the
      simulator that made it; any other refuses it.

      A release carries system apps (lib-apps/: the clock and Settings), installed on a phone of
      several apps (--install, --apps, --app, --pair) and started only when needed, in place of
      the code-less stand-ins. --system-apps installs them beside a single app too;
      --no-system-apps leaves them out.

      --adb makes the simulator a device adb and Android Studio see, as an emulator is:
      emulator-5554 (the first free port pair), with adb install / uninstall / shell / push /
      pull, the emulator console, and the emulator gRPC endpoint Studio's Running Devices
      window streams the display over. An install swaps in a simulator booted on the new APK.

      --control stdio adds a JSON-lines control channel on stdin/stdout: tap, swipe, type,
      read the UI hierarchy, take screenshots, start activities and services, send broadcasts,
      query providers; "restart" and "update" {"apk":…} replace the app in a fresh JVM, its
      data kept. See docs/SIMULATOR.md. This is what agents and the MCP server use. The
      simulator has no window by default; --window shows one, so you watch the agent drive the
      app: each tap and swipe it sends is drawn over the window (never into its screenshots) and
      the command shown along the bottom.

      Someone else on this machine can join a session that has this channel, a --desktop window or
      an IDE's: `android-simulator attach` (`attach --help`), or the MCP server's
      simulator_attach. Only this user's processes can; ANDROID_SIMULATOR_SHARE=0 stops it.

      --desktop runs the app as a desktop app: a window of its own that resizes the app's display
      as you resize it, the host's browser for its links, the host's file dialogs for its pickers,
      the host's clipboard, and its data kept between launches (in --profile). Add --control
      stdio and an agent shares the window. `desktop install <app.apk>` gives the app a launcher
      in the desktop's own menu (`desktop --help`). See docs/design/SIMULATOR_DESKTOP.md.

      `open <app.apk>` opens a watch face as a desk clock (--desk-clock: the face alone in a
      round window that goes to ambient when nobody looks at it) and anything else with
      --desktop; `open --register` makes it an "Open with" choice for .apk files (`open --help`).

      Needs Java 21+ (--java, or COMPOSE_PREVIEW_SIMULATOR_JAVA) and an Android SDK platform
      (ANDROID_HOME or local.properties sdk.dir).

      Options:
        --control stdio       JSON-lines control channel on stdin/stdout.
        --adb                 Serve the device to adb and Android Studio (see above); an
                              APK given too is installed, not started, as is the
                              --project build (built once; no --live).
        --grpc-port <n>       With --adb, the emulator gRPC port (default 8554 + the
                              console port's offset from 5554).
        --desktop             The app as a desktop app (see above).
        --desk-clock          A watch face alone on the desk (see above); `open --help` lists
                              its options (--size, --ambient-after, --tray, --screensaver,
                              --still <png>, --window-shape, --complication).
        --profile <dir>       With --desktop, where the app's data is kept between launches
                              (default: the platform's data directory, android-simulator/apps/
                              <package>).
        --no-profile          With --desktop, start from nothing and keep nothing.
        --blockers            Print what the APK uses that the simulator cannot run (native
                              libraries without a desktop build, Play APIs it does not
                              simulate) or only simulates, as JSON, and exit.
        --links <policy>      With --desktop, what a web link the app opens does: ask (once a
                              session; the default), open, or block.
        --sandbox <mode>      With --desktop, the app's sandbox: auto (the default: bubblewrap
                              on Linux where it runs, else none with a warning), bwrap (fail
                              without it), seatbelt (macOS's sandbox-exec; opt-in, untested),
                              or none. The app and its converter then see the
                              system's software, their own jars and caches, the app's profile
                              and the shell's shared directory, and nothing else of yours.
        --no-sandbox          Same as --sandbox none: for a container that forbids user
                              namespaces, or your own debug builds.
        --sandbox-network <n> With a sandbox, the app's network: proxy (the default: through
                              the shell, which records each host), none, or host (unfiltered).
        --allow-host <host>   With the proxy, a host the app may reach (repeatable; a domain
                              takes its subdomains); without any, every host. Never this
                              machine's own loopback.
        --host-approval <mode>
                              With the proxy, a host off --allow-host waits for an answer
                              instead of being refused (with no --allow-host, every host
                              does): ask (a dialog for the person; an agent is told too) or
                              agent (a hostRequest event, answered with the hosts command).
                              Answers last the session; a grant covers subdomains.
        --allow-host-ports <ports>
                              With the proxy, ports of this machine's own loopback the app
                              may reach as 10.0.2.2 (a local backend, the Firebase
                              emulators), e.g. 8080,9099.
        --headless            No window (the default with --control stdio, and when there is no
                              display).
        --window              With --control stdio, show the window too.
        --hide-agent          Do not draw the control channel's actions over the window.
        --findings <sel>      Opt in to runtime findings: problems the simulator notices as the
                              app runs (crashes, main-thread stalls, touch targets, contrast,
                              round-screen clipping, system-bar overlap, ...), each naming the
                              Android skill that fixes it. <sel> is all, a group (a11y, anr,
                              wear, e2e, ...) or a rule id, comma-separated; repeatable.
                              `findings` events, and the `findings` command, list them.
        --findings-ignore <sel>
                              Rules to leave off, as for --findings (e.g. a11y.contrast).
        --anr-timeout <sec>   Report an ANR (an `error` event, kind `anr`, with the main thread's
                              stack) when app code keeps the main thread for this long.
                              Default 5, as a device waits; 0 never reports one.
        --screen-reader       Start with the simulated screen reader enabled (TalkBack-style
                              linear traversal, announcements, accessibility actions only).
        --input-mode <mode>   How label `tap` steps in a --scenario run: touch (default),
                              screen-reader (linear traversal + ACTION_CLICK), keyboard
                              (Tab focus + Enter/Space), or switch (actionable scanning).
        --dont-keep-activities
                              Developer options' "Don't keep activities": each activity is
                              destroyed as it stops, keeping only its saved state, and created
                              again from it when it comes back (settings put global
                              always_finish_activities 1 turns it on while the app runs).
        --detect-leaks        Find leaked activities as LeakCanary would, without it in the APK:
                              each destroyed activity still reachable 5 s later is analysed
                              with Shark and its leak trace written to logcat (LeakDetector).
                              The `leaks` command checks and analyses on request without it.
        --strict-mode         Run the app's main thread and VM under StrictMode from launch, as
                              a debug build that enables it does: violations in logcat
                              (StrictMode), `strictMode` events and the `strictMode` command.
        --privacy-canaries    Seed marked fake canary data (email, name, phone, location, contacts,
                              Android ID, Advertising ID, IMEI, clipboard, shared file), record
                              sensitive API reads with calling stacks, and scan HTTP/SDK/file/log/
                              intent egress per SDK (`privacy` events and the `privacy` command).
        --inspect-network     Record the app's OkHttp 5 traffic from launch (the `http`
                              command, `http` events, the window's Tools → Network
                              Inspector, HAR export). Without it, recording starts when asked.
        --no-inspect-network  Leave the app's OkHttp untouched: no inspector at all.
        --log-network <level> Write the app's OkHttp 5 exchanges to logcat (NetworkInspector) as
                              HttpLoggingInterceptor does, without it in the APK: basic,
                              headers or body. Credential headers are always redacted.
        --network-replay <file.har>
                              Replay matching OkHttp 5 requests from a HAR 1.2 recording
                              without hitting the network (works with --network offline).
        --network-replay-miss <mode>
                              What an unmatched request does under --network-replay: fail
                              (default, fails the call and emits an `error` event), pass
                              (hits the real network) or error (emits `error` and passes).
        --http-proxy <host:port>
                              Send all of the app's HTTP and HTTPS traffic to this proxy (a
                              MockServer you program over its own API); the app's loopback
                              stays direct. The simulated network still applies.
        --proxy-ca <pem>      A CA the app trusts as well as the usual roots: the one your
                              proxy signs its HTTPS answers with (repeatable).
        --fake-services <set> Answer the services an app's engine calls by itself, rather
                              than the real ones: unity (Unity's analytics and remote settings,
                              for its Java and native clients alike).
        --user-ca <pem>       A CA installed as the device's user CA (repeatable): trusted where
                              the app's network security config names `user` (PEM or DER).
        --pcap <file>         Write a Wireshark capture (pcapng) of the app's TCP connections
                              from launch; a named pipe streams it to a live Wireshark.
        --qualifiers <q>      Resource qualifiers for the display, Robolectric syntax
                              (default by form factor; e.g. w411dp-h891dp-xxhdpi-night).
        --form-factor <f>     phone | wear | tv | glimmer | xr | quest | car; detected from the APK when absent.
                              phone ${ApkFormFactor.PHONE.qualifiers}, wear ${ApkFormFactor.WEAR.qualifiers}
                              (drawn round), tv ${ApkFormFactor.TV.qualifiers} (1080p Android TV),
                              glimmer ${ApkFormFactor.GLIMMER.qualifiers},
                              xr ${ApkFormFactor.XR.qualifiers} (a home-space panel),
                              quest ${ApkFormFactor.QUEST.qualifiers} (a Horizon OS 2D panel),
                              car ${ApkFormFactor.CAR.qualifiers} (a Car App Library
                              app's templates, drawn by the simulator's car host).
        --device <preset>     Start as phone, foldable (open, with its fold), foldable-folded,
                              tablet or desktop, at hdpi; in place of --qualifiers.
        --network <mode>      Start on wifi (default), cellular (metered), ethernet, vpn,
                              captive (Wi-Fi without internet) or offline; add ,airplane
                              (or just airplane) for airplane mode. Offline, the app's
                              real connections fail as on a device. A paired watch is on
                              wear: Bluetooth through its phone, else Wi-Fi, else LTE if
                              ,lte gives it that radio.
        --location <place>    Default startup location: a city name (e.g. London, New York,
                              Tokyo), coordinates `lat,lng`, or `none` (default: Mountain View,
                              matching the Android Emulator; or $LOCATION_ENV). Offline Geocoder
                              resolves built-in cities and custom places set via the `location`
                              command.
        --image <profile>     Emulator-style system image profile gating GMS, Play Store,
                              and ATD capabilities: google_apis_playstore (default; aliases
                              playstore, play), google_apis (google, gms), google_atd,
                              aosp (default), or aosp_atd (atd).
        --screen-lock         Start with a screen lock set (KeyguardManager.isDeviceSecure),
                              as {"cmd":"biometric","secure":true} sets one later: cloud
                              backup and cloud-backed restore keys need one. For
                              --instrument and --android-test runs, which have no
                              control channel.
        --browser <mode>      What a link the app opens in the browser (a Custom Tab too)
                              does (default device, below).
                              script: the page stays open until the browser command
                              answers it with the URL the browser went to (an OAuth
                              redirect reaches the app's intent filter) or closes it.
                              host: the page opens in the host's Chromium (headless with no
                              display or with --headless; 10.0.2.2 is mapped to 127.0.0.1);
                              its navigation to the app's scheme (myapp://…, intent:) is
                              started on the device and the tab closes. The browser command
                              fills, clicks, evaluates and screenshots its pages.
                              device (the default): a browser screen on the device, its
                              page rendered by a host Chromium (COMPOSE_PREVIEW_CHROMIUM,
                              else found on PATH); an app's scheme the page goes to comes
                              back as an intent. Without a Chromium, links are handed off.
                              Unattended runs (--instrument, --android-test, --scenario)
                              and --desktop default to none.
                              none: no browser; a link is a handoff event.
        --webview <mode>      What the app's android.webkit.WebView is, whatever --browser
                              says: chromium (the default) loads and draws its pages in a
                              host Chromium, the device browser's (without one, a webview
                              error event says so and the WebView stays blank); none is
                              Robolectric's WebView, which loads nothing and starts no
                              Chromium, for runs that must not start a browser.
        --cutout <shape>      The display's cutout, as the emulator's cutout overlays shape
                              it: none (the default), punch-hole, tall, double, corner or
                              waterfall. Apps see it in WindowInsets.getDisplayCutout() and
                              displayCutout() insets; screenshots draw it black. Change it
                              later with the display command's cutout.
        --audio <mode>        Sound playback for AudioTrack, MediaPlayer and SoundPool:
                              host plays to the host's speakers (the default when a window
                              is open, falling back to real-time pacing when the host has no
                              audio device); mute paces and meters audio silently (the
                              default headless / --control stdio); none keeps Robolectric's
                              no-op audio shadows.
        --audio-record <path> Record rendered PCM audio to a WAV file at <path>.
        --asset-links <mode>  Digital Asset Links on a Restore Credential's create: the
                              rp.id's https://<rp.id>/.well-known/assetlinks.json must
                              name the app's package and its signing certificate's
                              SHA-256 with delegate_permission/common.get_login_creds
                              (or .handle_all_urls). report (default): the result is in
                              restoreCredential's state and an event, the create goes
                              ahead. enforce: a failed check fails the create, as Play
                              services fails a request it cannot validate. off: no check.
        --asset-links-file <host=path>
                              A copy of host's assetlinks.json, read instead of fetching
                              it (offline CI). Repeatable.
        --map-tiles <src>     Raster map tiles under Google Maps' MapView / GoogleMap and
                              the car host's map templates: osm (OpenStreetMap's tile
                              server), none (default: a plain grid, the same offline and
                              in CI) or a tile URL template with {z}, {x} and {y}. Tiles
                              are fetched through the device's network, cached on disk
                              under the simulator cache, and credited on the map.
        --play-services <s>   Google Play services as availability checks report it:
                              installed (default; SUCCESS, version 26.48.32), none
                              (SERVICE_MISSING), outdated, disabled or invalid, for an
                              app's error paths. With --pair, both devices.
        --wear-companion <c>  The phone's Wear OS companion app, which the Wearable Data
                              Layer needs on a phone: none, pixel (Pixel Watch app) or
                              samsung (Galaxy Wearable). Default: none for a phone
                              launched alone, so every Wearable call fails with
                              API_NOT_CONNECTED as on a phone with no watch app; pixel
                              with --pair or --data-layer agent. The package is
                              installed and is what getCompanionPackageForNode names.
                              A watch always has the Data Layer.
        --state <file>        Start the device in a known state: a JSON or YAML file whose
                              keys are control commands and values their arguments
                              (`auth: {email: ...}`, `battery: {level: 12}`). Repeat to
                              layer files; a later one wins. Defaults apply to whatever
                              a file leaves out. See docs/SIMULATOR.md "Device state".
        --from-snapshot <name|dir>
                              Start from a named snapshot ({"cmd":"snapshot","save":"<name>"},
                              kept per package under ~/.local/state/android-simulator/
                              snapshots, or XDG_STATE_HOME's) or a snapshotData directory: the app's data,
                              external storage, Play services data and permissions are in
                              place before Application.onCreate(), and the --state it was
                              saved with applies when no --state is given.
        --firebase-emulator <spec>
                              Connect Firebase SDKs (Auth, Firestore, Realtime Database,
                              Storage, Functions) to a real Firebase Local Emulator Suite:
                              `auth` or `auth,firestore` (auto-starts the requested emulators
                              via `firebase` or `npx firebase-tools` with a temporary
                              `firebase.json` if not already running), `auto` (discover via
                              Hub at 127.0.0.1:4400), `hub=host:port`,
                              `auth=9099,firestore=8080,...`, or a `firebase.json` path.
                              Without an address for Auth, an app with Firebase Auth
                              signs in on the simulator's own Auth emulator; `auth=none`
                              turns that off.
        --firebase-live       Let the app reach the real Firebase. Without it, Firebase's own
                              hosts are refused and its telemetry stays in the simulator.
        --firebase-project <id>
                              Firebase project ID override for emulator admin/wiring
                              (defaults to `.firebaserc`, the APK's `project_id` string
                              resource from `google-services.json`, or `demo-simulator`).
        --display <spec>      Connect a secondary display at launch (repeatable): a size in
                              dp with an optional density, then name=, type= (external,
                              virtual, rear) — e.g. 1280x720@mdpi,name=TV. Each gets its
                              own window; Presentation and launch-display activities use it.
        --launcher            A system UI under the app. On a phone, a home screen: HOME and
                              Back from the app's root go there, its icons reopen the app, a
                              long press shows its shortcuts, and the app's widgets are placed,
                              sized, updated and tapped there as a phone's launcher does. On a
                              watch: watch face, launcher, notification stream, tiles carousel
                              and quick settings, reached by back, the side button and swipes.
        --widget <provider>   Start with the app's widget <provider> (a receiver class or its
                              short name) on the home screen (repeatable; implies --launcher).
        --tile <service>      Wear: a tile or Wear Widget in the carousel at launch
                              (repeatable; implies --launcher). With --pair, the watch's.
        --no-auto-surfaces    Wear: don't put the app's Wear Widgets in the carousel or its
                              complication data sources on the watch face at launch. By default
                              both are added, and an app with either gets the watch's system UI.
        --watchface <face>    Wear: set an androidx watch face service, Declarative Watch Face
                              Format resource id, WFF package, or WFF .apk file at launch
                              (implies --launcher).
        --dwf-runtime <apk>   Wear: DeclarativeWatchFaceRuntime.apk (used automatically on Wear
                              when cached in `dwf-runtime` or set via COMPOSE_PREVIEW_DWF_RUNTIME_APK;
                              pass `auto` to also pull from an adb-connected Wear emulator, or
                              `none` to force the built-in WFF -> RemoteCompose compiler).
                              Converted once and cached; pre-warm with --prepare.
        --theme-from-watchface, --no-theme-from-watchface
                              Apply Material 3 dynamic system colors derived from the active
                              Wear watch face to Tiles, Glance widgets, and apps (default: on).
        --global-status-bar   Wear: enable the Wear OS 7.1 Canary global system status bar
                              (API 37.2, defaults --sdk to 37). Only activates for apps targeting
                              API 35+ with com.google.wear.ENABLE_GLOBAL_STATUS_BAR=true.
        --scenario <file>     Run a declarative JSON/YAML scenario over the simulator control
                              channel, write snapshots + report.json, and exit 0/2. Its
                              state, launch and browser keys add fixtures and flags; its
                              matrix runs it once per device, locale, font scale and theme.
        --record <file>       Record window or --control stdio inputs as a scenario YAML
                              (resolving taps to selectors, inserting screen-change waitFor
                              steps, capturing crashes and starting --state fixture).
        --report-dir <dir>    Output directory for --scenario snapshots and report.json.
        --update-goldens      With --scenario: write each frame.matchesGolden golden from
                              this run instead of comparing against it.
        --instrument <test.apk>
                              Run an instrumentation APK's tests (assembleDebugAndroidTest)
                              against the app, inside the simulator, then exit 0 when all
                              pass. A prototype: AndroidJUnit4 runs on androidx.test's
                              device runner, on a thread of its own, the main thread looping.
        --android-test        With --project: run the module's androidTest suite as
                              --instrument does, from what the compiler wrote over APKs
                              converted once. The first run builds both APKs; later runs
                              compile, and only what packaging alone delivers rebuilds one.
        --tests <list>        With --instrument: Class or Class#method, comma-separated.
        --test-report <file>  With --instrument: also write a JUnit XML report.
        --test-json <file>    With --instrument: also write the results as JSON (each test's
                              class, method, status, duration and failure; for agents).
        --coverage-out <dir>  With --instrument: write JaCoCo .ec execution data into <dir> when
                              the instrumented APK carries JaCoCo runtime instrumentation.
        --additional-test-output-dir <dir>
                              With --instrument: directory exposed via
                              android.test.additionalTestOutputDir for extra test artifacts.
        --shards <n>          With --instrument: split the tests across n simulators run at
                              once (as AndroidJUnitRunner's numShards), merging their reports.
        --pool                With --instrument: run in a simulator a background pool started
                              ahead of the run, and leave one started for the next
                              ($POOL_ENV=1 does the same). --pool-stop ends the pool.
        --font-scale <f>      Font scale (default 1.0).
        --debug               Run the simulator JVM with a JDWP agent on a free loopback port
                              (printed on stderr), so jdb or an IDE's "Remote JVM Debug"
                              attaches to the app's code; --adb's device always does, behind
                              jdwp:<pid>.
        --debug-port <port>   The JDWP agent's port (implies --debug; one simulator JVM).
        --wait-for-debugger   Stop the simulator JVM before main until a debugger attaches and
                              resumes it, as am set-debug-app -w does (implies --debug).
        --max-heap <size>     Each simulator JVM's maximum heap, e.g. 2g (default: an eighth
                              of the machine's memory, 768m to 2g, for each of a pair).
        --fingerprint <f>     Build.FINGERPRINT (default Robolectric's "robolectric", which some
                              apps check to skip real work under tests; MeshCore's watch does).
        --model <m>           Build.MODEL (default Robolectric's "robolectric"); e.g.
                              sdk_gphone64_x86_64 for AndroidX screenshot tests' goldens.
        --prop <name=value>   A system property the device starts with, and the Build field Android
                              reads from it, e.g. ro.build.tags=release-keys (repeatable; on
                              apksim only).
        --screen-size <WxH>   The display's exact pixels in place of --qualifiers' width and
                              height in dp, e.g. 1080x2400 for an API 35 emulator (411.4x914.3dp
                              at 420dpi); Robolectric's WxH qualifier, as --qualifiers can give.
        --sdk <n>             Android API level to simulate (default ${SimulatorRuntimeSupport.DEFAULT_SDK}).
        --jar <path>          Extra classes jar ahead of Robolectric (repeatable).
        --plugin <path>       SimulatorPlugin jar or directory of jars discovered via
                              ServiceLoader (repeatable).
        --disable-plugin <id> Disable a SimulatorPlugin by id (repeatable or comma-separated;
                              use {"cmd":"plugins"} to list active plugin ids).
        --no-providers        Do not create the manifest's content providers at startup.
        --pair <watch.apk>    Also run a Wear OS APK in a second simulator, paired with this
                              one over a simulated Wearable Data Layer: messages, requests,
                              data items and capabilities cross between the two apps. With
                              --control stdio, a command's "device":"watch" sends it to the
                              watch, and every output line carries its "device"; every log
                              line is prefixed [phone] or [watch].
        --data-layer agent    Simulate the Wearable Data Layer with no second simulator: the
                              control channel plays the peer devices. What the app sends is a
                              "datalayer" event of kind "send"; {"cmd":"dataLayer","action":...}
                              connects, disconnects, puts, deletes, messages and replies.
        --pair-qualifiers <q> The paired watch's display (default ${ApkFormFactor.WEAR.qualifiers}).
        --no-world            Run no world beside the device's apps. By default each
                              device has one: a process on the device's bus serving
                              system services (thermalservice) to every app over
                              binder-wire/1, as system_server does, that also keeps the
                              device's notifications (the shade of the app on screen
                              lists every app's), pending intents, battery, network and
                              clock, and bridges a pair's notifications to the watch.
                              Without it each app keeps its own, as it did alone.
        --host-status-bar     Experimental: the host draws a phone's status bar, a
                              Remote Compose document over the device's world, and
                              composites it into screenshots; the app's simulator keeps
                              the bar's window (its inset, swipe and node) but not its
                              icons. Needs the world.
        --backend <engine>    What the app runs on: aglose (apksim) or robolectric. The default on
                              Linux is apksim, whose build, about 420 MB, is downloaded once. It
                              takes the display, --form-factor, --window, --control and --project
                              options among others. A launch with an option or a scenario step it
                              has no answer to runs on Robolectric and says so; with --backend
                              aglose it is refused. Elsewhere the default is robolectric.
                              ANDROID_SIMULATOR_BACKEND sets another default. With
                              --desktop the default is robolectric too, and aglose gives a phone
                              app the same window, sandbox and kept data.
        --backend adb         Experimental: install and run the app on a device that adb reaches
                              (Waydroid, an emulator, a phone), driven over adb. It takes
                              --serial <serial> (needed with several devices), --fresh (clear the
                              app's data first) and --uninstall (remove the app at the end, unless
                              it was there before), and refuses the simulator's other options.
        --backend <device>=apksim
                              Experimental: run that device's app in the Android CLI's
                              `android apksim` (the real AOSP framework on a host ART) via
                              `android-simulator apksim-bridge`, as `--pair w.apk --backend
                              watch=apksim`. On the control channel as any device, but on no
                              device bus; not the first device (repeatable). Beside another
                              device it is paired with it, so it needs --experimental.
        --experimental        Let a --backend apksim device join the launch's Wearable Data
                              Layer, as a Robolectric device does: phone and watch pair across
                              backends. Relies on undocumented apksim internals and may break
                              on any `android update`; do not rely on it.
        --one-process         Run all of an app's components in its one simulator, whatever
                              android:process they declare. By default each other process
                              (":remote") is a simulator of its own, started when something
                              calls into it, sharing the app's data directory.
        --relaunch            With --backend aglose: start the app again when it finishes, and open
                              it again when Back leaves it, as there is no home screen.
        --install <other.apk> Install another app on the same device (repeatable), in a
                              simulator of its own: each app's PackageManager lists the
                              others, and calls between them (App Functions) cross over the
                              device's bus. The first APK is on screen; the others start
                              without an activity. With --control stdio, a command's
                              "device":"phone/<package>" (or the package) sends it to that app.
        --home <launcher.apk> A launcher app as the phone's home screen, in place of the
                              simulator's own (--launcher): installed beside the app, in a
                              simulator of its own, and brought on screen by HOME, Back
                              from an app's root and `am start -c ...HOME`. It holds the
                              HOME role and lists and starts the device's apps. With no
                              app, the device boots to it.
        --apps <dir>          Install every APK in <dir> on the phone, none started until
                              needed: a launcher's tap, another app's call into one (a
                              service, provider, broadcast or activity), or a command to
                              "phone/<package>". The index in <dir>/.android-simulator keeps
                              their manifests and, once each has run, its label and icons,
                              and follows APKs added, replaced or removed. With no APK or
                              --home, the device boots to its home screen. With --index,
                              each app not yet indexed runs once, headless, to tell its
                              label and icons, and the command exits.
        --app <device>:<apk>  Run an app on a device (repeatable): the whole topology, as
                              --app phone:a.apk --app phone:b.apk --app watch:w.apk. A device
                              named watch (or watch-…) is a Wear OS watch, any other a phone.
                              Apps on a device share it as with --install; devices share the
                              Wearable Data Layer, which delivers between the same package on
                              each. An app alone on its device is "device":<device>; apps
                              sharing one are <device>/<package>. Without an APK argument the
                              first --app is the one on screen.
        --project <dir>       The app's Gradle build: the APK becomes optional (it is built),
                              and the control channel's "reload" compiles an edit and hot-swaps
                              a composable change into the running app (its activity re-created,
                              what a rotation keeps kept), or restarts the app on just the changed
                              classes, with no dexing or APK.
        --module <name>       With --project: the app module (default app).
        --pair-module <name>  With --project: also build this Wear OS module and pair it as
                              the watch (`--pair`), assembling both in one Gradle run.
        --variant <name>      With --project: the variant (default debug).
        --live                With --project: reload after every edit to the sources.
        --no-warm-compile     With --project: compile every reload with Gradle. By default an
                              edit to .kt files alone compiles those files in a warm Kotlin
                              compiler (the project's own version, from the Gradle cache), and
                              Gradle compiles whatever that cannot.
        --gradle-arg <arg>    With --project: a Gradle argument (repeatable), e.g.
                              --max-workers=2 or --configuration-cache.
        --standby             Keep a second simulator JVM prepared up to the app's own code,
                              so "restart" and "reload" take seconds (the default with
                              --project; --no-standby turns it off). Needs an APK; not
                              with --adb.
        --java <path>         The JDK (home or java binary) to run the simulator on.
        --prepare             Convert and cache the APK, print the classes jar, and exit.
        --prepare-runtime     Validate Java/SDK and provision the Android sidecar + android-all
                              runtime for --sdk without launching an APK, then exit.
        --verbose, -v         Print the cache entry and the launched command.
        --version, -V         Print the version and exit.
        --help, -h            Show this help.
      """
        .trimIndent()

    internal val USAGE_SYNOPSIS: String =
      USAGE.lineSequence().takeWhile { it.isNotBlank() }.joinToString("\n")

    internal fun cliVersion(
      implementationVersion: String? =
        AndroidSimulatorCommand::class.java.`package`?.implementationVersion,
    ): String = implementationVersion?.takeIf { it.isNotBlank() } ?: "dev"
  }
}

/** The browser modes `--browser` takes. */
internal val BROWSER_MODES = listOf(BROWSER_DEVICE, "script", BROWSER_HOST, BROWSER_NONE)

/**
 * The browser a launch runs with: [flag] (`--browser`) when given, else the device's own browser
 * ([BROWSER_DEVICE]) for a device a person or an agent drives, as a phone has one. Unattended runs
 * ([unattended]: `--instrument`, `--android-test`, `--scenario`) and the desktop app ([desktop],
 * whose links the host's own browser opens) keep the handoff ([BROWSER_NONE]): a test or a scenario
 * should not depend on a Chromium being installed, nor start one.
 */
internal fun browserMode(flag: String?, desktop: Boolean, unattended: Boolean): String =
  flag ?: if (desktop || unattended) BROWSER_NONE else BROWSER_DEVICE

/** The simulator's system property for `--browser` (`ScriptBrowser.PROPERTY`). */
internal const val BROWSER_PROPERTY = "composeai.simulator.browser"

/** `--webview chromium` (the default): the app's WebView is a host Chromium's page. */
internal const val WEBVIEW_CHROMIUM = "chromium"

/** `--webview none`: Robolectric's WebView, which loads nothing and starts no Chromium. */
internal const val WEBVIEW_NONE = "none"

/** The modes `--webview` takes. */
internal val WEBVIEW_MODES = listOf(WEBVIEW_CHROMIUM, WEBVIEW_NONE)

/** The simulator's system property for `--webview` (`WebViews.MODE_PROPERTY`). */
internal const val WEBVIEW_PROPERTY = "composeai.simulator.webview"

/**
 * The property `--webview [flag]` sets: none when unset, since the simulator's default is
 * [WEBVIEW_CHROMIUM] for every launch kind (driven, unattended, the Kotlin client's), independent
 * of `--browser`.
 */
internal fun webViewProperties(flag: String?): Map<String, String> =
  flag?.let { mapOf(WEBVIEW_PROPERTY to it) }.orEmpty()

/** The shapes `--cutout` takes (`DisplayCutouts.Shape`). */
internal val CUTOUT_SHAPES = listOf("none", "punch-hole", "tall", "double", "corner", "waterfall")

/** The simulator's system property for `--cutout` (`DisplayCutouts.PROPERTY`). */
internal const val CUTOUT_PROPERTY = "composeai.simulator.cutout"

/** `--user-ca <file>`: the device's user-installed CAs, path-separated (`NetworkSecurity`). */
internal const val USER_CA_PROPERTY = "composeai.simulator.userCa"

internal const val AUDIO_HOST = "host"
internal const val AUDIO_MUTE = "mute"
internal const val AUDIO_NONE = "none"
internal val AUDIO_MODES = listOf(AUDIO_HOST, AUDIO_MUTE, AUDIO_NONE)
internal const val AUDIO_PROPERTY = "composeai.simulator.audio"
internal const val AUDIO_RECORD_PROPERTY = "composeai.simulator.audioRecord"

internal fun audioProperties(mode: String?, record: String?): Map<String, String> = buildMap {
  if (mode != null) put(AUDIO_PROPERTY, mode)
  if (!record.isNullOrEmpty()) put(AUDIO_RECORD_PROPERTY, File(record).absolutePath)
}

/** The simulator's system properties for `--map-tiles` (`MapTiles.PROPERTY`, `CACHE_PROPERTY`). */
internal const val MAP_TILES_PROPERTY = "composeai.simulator.mapTiles"

internal const val MAP_TILES_CACHE_PROPERTY = "composeai.simulator.mapTilesCache"

/** `osm`, `none`, or an http(s) tile URL template with `{z}`, `{x}` and `{y}`. */
internal fun validMapTiles(spec: String): Boolean =
  spec == "osm" ||
    spec == "none" ||
    ((spec.startsWith("https://") || spec.startsWith("http://")) &&
      listOf("{z}", "{x}", "{y}").all { it in spec })
