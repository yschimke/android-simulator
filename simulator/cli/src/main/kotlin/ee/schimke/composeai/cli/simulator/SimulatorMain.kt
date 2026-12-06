package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.HostNativesProvision
import ee.schimke.composeai.cli.simulator.mcp.SimulatorMcpCommand
import ee.schimke.composeai.cli.simulator.remote.RemoteCommand
import java.io.File
import kotlin.system.exitProcess

/**
 * Standalone CLI entrypoint for `android-simulator` when packaged as its own distribution
 * (`:simulator-cli:installDist` / `:simulator-cli:distTar`).
 */
fun main(args: Array<String>) {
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
    "scenario" -> ScenarioCommand(list.drop(1)).run()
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
    "host-natives" -> {
      val apks = list.drop(1).flagValuesAll("--apk").map(::File)
      val root = HostNativesProvision.provisionAll(apks)
      if (root == null) exitProcess(1)
      println(root.absolutePath)
    }
    else -> AndroidSimulatorCommand(list, invokedAs = "android-simulator").run()
  }
}
