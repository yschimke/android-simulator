package ee.schimke.composeai.cli.simulator.mcp

import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonObject

/**
 * `android-simulator mcp serve`: the `simulator_*` MCP tools on stdio, served from the simulator's
 * own distribution so a new control command and its tool schema ship in one release.
 *
 * The tools are [SimulatorMcp], moved here from compose-preview-mcp with their names, schemas and
 * `android_simulator_*` aliases unchanged; each simulator is a child `android-simulator <apk>
 * --control stdio` of this distribution ([SimulatorMcp.defaultStarter]). JSON-RPC goes over stdout,
 * so everything else this process says goes to stderr.
 */
internal class SimulatorMcpCommand(private val args: List<String>) {

  fun run() {
    when (args.firstOrNull()) {
      "serve" -> {
        val unknown = args.drop(1).filter { it != APP_FUNCTIONS_FLAG }
        if (unknown.isNotEmpty()) {
          System.err.println("android-simulator mcp serve: unknown option '${unknown.first()}'")
          System.err.println(USAGE)
          exitProcess(1)
        }
        serve(appFunctions = APP_FUNCTIONS_FLAG in args || SimulatorMcp.defaultAppFunctions())
      }
      null,
      "help",
      "--help",
      "-h" -> println(USAGE)
      else -> {
        System.err.println("android-simulator mcp: unknown subcommand '${args.first()}'")
        System.err.println(USAGE)
        exitProcess(1)
      }
    }
  }

  private fun serve(appFunctions: Boolean) {
    // kotlin-logging (under the MCP SDK) announces itself on stdout, which is the JSON-RPC stream.
    // It reads this once, when the first logger is made, so it has to be set before the SDK loads.
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    val sessions = SessionRegistry()
    lateinit var session: McpSession
    val simulators =
      SimulatorMcp(
        appFunctions = appFunctions,
        onToolsChanged = { sessions.forEach { it.notifyToolListChanged() } },
        roots = { session.rootDirectories() },
      )
    session =
      McpSession(
        serverInfo = Implementation(name = SERVER_NAME, version = version()),
        options = composePreviewServerOptions(),
        input = System.`in`,
        output = System.out,
        configure = { sdkSession ->
          installComposePreviewHandlers(
            sdkSession = sdkSession,
            session = session,
            listTools = { simulators.toolDefs() },
            listPrompts = { emptyList() },
            getPrompt = { name, _ -> throw IllegalArgumentException("unknown prompt: $name") },
            callTool = { name, arguments, _ ->
              val input = arguments as? JsonObject ?: JsonObject(emptyMap())
              simulators.handle(name, input)
                ?: errorCallToolResult(
                  "unknown tool: $name (this server has the simulator_* tools)",
                )
            },
            listResources = { simulators.resourceDescriptors() },
            readResource = { uri, _ ->
              simulators.readResource(uri)
                ?: throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "unknown resource: $uri")
            },
            subscribe = {},
            unsubscribe = {},
          )
        },
        onClose = { runCatching { simulators.shutdown() } },
        instructions = { INSTRUCTIONS },
      )
    sessions.register(session)
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { simulators.shutdown() } })
    System.err.println(
      "android-simulator mcp: serving the simulator_* tools on stdio" +
        if (appFunctions) ", with each launched app's App Functions as app_* tools" else "",
    )
    session.start()
    session.awaitClose()
    sessions.unregister(session)
    runCatching { simulators.shutdown() }
  }

  private fun version(): String =
    SimulatorMcpCommand::class.java.`package`?.implementationVersion ?: "dev"

  internal companion object {
    const val SERVER_NAME: String = "android-simulator"
    const val APP_FUNCTIONS_FLAG: String = "--app-functions"

    val INSTRUCTIONS: String =
      """
      Runs Android, Wear OS, car and XR APKs in Robolectric's simulator: no emulator or device.
      Start with simulator_launch on an APK (or a Gradle project and module), then drive it with
      simulator_command, look with simulator_screenshot, and read simulator_logs when something
      fails. To drive the app a person already has open, on a server's page (they give you a link),
      in their IDE or in a window, join it with simulator_attach instead of launching another. The
      android-simulator skill has the workflows. With simulator_launch appFunctions (or
      this server's --app-functions) each App Function the app declares is a tool of its own,
      app_<function>, called as Android calls it for an agent.
      """
        .trimIndent()

    val USAGE: String =
      """
      Usage: android-simulator mcp serve [--app-functions]

      Serves the simulator_* MCP tools on stdio for an agent host. Register it as a stdio server
      whose command is `android-simulator` with the arguments `mcp serve`.

      --app-functions   expose each launched app's App Functions as MCP tools (app_<function>),
                        each called as Android calls it for an agent; a launch can also opt in
                        (or out) with simulator_launch appFunctions

      ANDROID_SIMULATOR_BINARY             the android-simulator launcher the tools start
                                           (default: this one)
      ANDROID_SIMULATOR_MCP_APP_FUNCTIONS  1 for --app-functions
      """
        .trimIndent()
  }
}
