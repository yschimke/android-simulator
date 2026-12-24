package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.FlutterHostEngine
import ee.schimke.composeai.cli.HostNativesProvision
import ee.schimke.composeai.cli.simulator.aglose.AgloseBridge
import ee.schimke.composeai.cli.simulator.mcp.SimulatorMcpCommand
import ee.schimke.composeai.cli.simulator.remote.RemoteCommand
import java.io.File
import kotlin.system.exitProcess

/**
 * Standalone CLI entrypoint for `android-simulator` when packaged as its own distribution
 * (`:simulator-cli:installDist` / `:simulator-cli:distTar`).
 */
fun main(args: Array<String>) {
  // Before anything prints: the simulator's lines are UTF-8, and so must be what passes them on.
  Utf8Stdio.install()
  // Before any AWT class loads: Java reads its UI scale once.
  ee.schimke.composeai.cli.simulator.desktop.HostUiScale.configure()
  val list = args.toList()
  // A bare android-simulator:// link: the web viewer's "Continue on desktop".
  if (list.firstOrNull()?.startsWith("${RemoteCommand.HANDOFF_SCHEME}://") == true) {
    return RemoteCommand(
        listOf("handoff") + list,
        launchLocal = { AndroidSimulatorCommand(it, invokedAs = "android-simulator").run() },
      )
      .run()
  }
  when (val verb = list.firstOrNull()) {
    "dwf-runtime" -> DwfRuntimeCommand(list.drop(1)).run()
    "mcp" -> SimulatorMcpCommand(list.drop(1)).run()
    "apksim-bridge" -> ApksimBridge.main(list.drop(1))
    "adb-bridge" -> AdbBridge.main(list.drop(1))
    "aglose-bridge" -> AgloseBridge.main(list.drop(1))
    "compare" -> CompareCommand(list.drop(1)).run()
    "scenario" -> ScenarioCommand(list.drop(1)).run()
    "shots" -> ShotsCommand(list.drop(1)).run()
    "store" -> StoreCommand(list.drop(1)).run()
    "self-update" -> SelfUpdateCommand(list.drop(1)).run()
    "remote" ->
      RemoteCommand(
          list.drop(1),
          launchLocal = { AndroidSimulatorCommand(it, invokedAs = "android-simulator").run() },
        )
        .run()
    "start",
    "cmd",
    "events",
    "logs",
    "stop",
    "sessions",
    "session-daemon" -> SimulatorSession.runVerb(verb, list.drop(1))
    "attach" -> AttachCommand(list.drop(1)).run()
    "host-natives" -> hostNatives(list.drop(1))
    else -> AndroidSimulatorCommand(list, invokedAs = "android-simulator").run()
  }
}

/**
 * `host-natives [--apk <apk>]... [--dir <dir>] [--platform <token>] [--index <url|file> | --ref
 * <tag>] [--all-versions] [--flutter-engine <revision>]...`: provision host builds of native
 * libraries ahead of an offline launch, into the cache or, with `--dir`, a directory a host without
 * network reads ([HostNativesProvision.HOST_NATIVES_DIR_ENV], a simulator service's
 * `SIM_HOST_NATIVES_DIR`). Prints the directory filled.
 */
private fun hostNatives(args: List<String>) {
  if ("--help" in args || "-h" in args) {
    println(HOST_NATIVES_USAGE)
    return
  }
  val ref = args.flagValue("--ref")
  val index = args.flagValue("--index")
  if (ref != null && index != null) {
    System.err.println("host-natives: --ref and --index name the index twice; give one")
    exitProcess(2)
  }
  val platform = args.flagValue("--platform") ?: HostNativesProvision.currentPlatformToken()
  if (platform != null && !Regex("(linux|macos|windows)-(x86_64|arm64)").matches(platform)) {
    System.err.println("host-natives: unknown platform $platform")
    exitProcess(2)
  }
  val apks = args.flagValuesAll("--apk").map(::File)
  val root =
    HostNativesProvision.provisionAll(
      apks = apks,
      platform = platform,
      dir = args.flagValue("--dir")?.let(::File),
      indexLocation = index ?: ref?.let(HostNativesProvision::pinnedIndexUrl),
      allVersions = "--all-versions" in args,
    )
  if (root == null) exitProcess(1)
  // Flutter's Linux engines, by revision: each Flutter APK's, and each one named.
  val flutter =
    apks.map(FlutterHostEngine::revisionsOf).filter { it.isNotEmpty() } +
      args.flagValuesAll("--flutter-engine").map { listOf(it) }
  if (flutter.isNotEmpty() && platform != "linux-x86_64") {
    System.err.println("host-natives: Flutter's host engine is built for linux-x86_64 only")
    exitProcess(1)
  }
  val fetcher = HostNativesProvision.defaultFetcher
  val failed = flutter.count { revisions ->
    if (revisions.size == 1 && !Regex("[0-9a-f]{40}").matches(revisions[0])) {
      System.err.println("host-natives: --flutter-engine takes a 40-hex engine revision")
      exitProcess(2)
    }
    FlutterHostEngine.provision(revisions, root, fetcher, FlutterHostEngine.storage()) == null
  }
  if (failed > 0) exitProcess(1)
  println(root.absolutePath)
}

private const val HOST_NATIVES_USAGE =
  """usage: android-simulator host-natives [--apk <apk>]... [--dir <dir>] [--platform <token>]
                                    [--index <url|file> | --ref <tag>] [--all-versions]
                                    [--flutter-engine <revision>]...

Provision host builds of the native libraries APKs carry, ahead of a launch without network.

  --apk <apk>        only what this APK needs (repeatable); default: each library's newest build
  --all-versions     with no --apk, every build of every library
  --dir <dir>        fill <dir> (and write the index it was filled from to <dir>/index.json)
                     instead of the cache; point COMPOSE_PREVIEW_HOST_NATIVES_DIR, or a simulator
                     service's SIM_HOST_NATIVES_DIR, at it
  --platform <token> linux-x86_64, linux-arm64, macos-arm64 or windows-x86_64; default: this host
  --index <url|file> the index to read; default: COMPOSE_PREVIEW_HOST_NATIVES_INDEX, else main's
  --ref <tag>        the index as of an android-simulator release tag (v0.37.0), for a
                     reproducible provision
  --flutter-engine <revision>
                     Flutter's Linux embedder engine for this engine revision (repeatable), which
                     a Flutter debug APK built on it runs on; a Flutter --apk provisions its own.
                     linux-x86_64 only

Every build's sha256 is checked against the index. Exits 1 when any build could not be provisioned."""
