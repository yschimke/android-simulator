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
      "serve" -> serve()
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

  private fun serve() {
    // kotlin-logging (under the MCP SDK) announces itself on stdout, which is the JSON-RPC stream.
    // It reads this once, when the first logger is made, so it has to be set before the SDK loads.
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    val simulators = SimulatorMcp()
    val sessions = SessionRegistry()
    lateinit var session: McpSession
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
    System.err.println("android-simulator mcp: serving the simulator_* tools on stdio")
    session.start()
    session.awaitClose()
    sessions.unregister(session)
    runCatching { simulators.shutdown() }
  }

  private fun version(): String =
    SimulatorMcpCommand::class.java.`package`?.implementationVersion ?: "dev"

  internal companion object {
    const val SERVER_NAME: String = "android-simulator"

    val INSTRUCTIONS: String =
      """
      Runs Android, Wear OS, car and XR APKs in Robolectric's simulator: no emulator or device.
      Start with simulator_launch on an APK (or a Gradle project and module), then drive it with
      simulator_command, look with simulator_screenshot, and read simulator_logs when something
      fails. The android-simulator skill has the workflows.
      """
        .trimIndent()

    val USAGE: String =
      """
      Usage: android-simulator mcp serve

      Serves the simulator_* MCP tools on stdio for an agent host. Register it as a stdio server
      whose command is `android-simulator` with the arguments `mcp serve`.

      ANDROID_SIMULATOR_BINARY   the android-simulator launcher the tools start (default: this one)
      """
        .trimIndent()
  }
}
