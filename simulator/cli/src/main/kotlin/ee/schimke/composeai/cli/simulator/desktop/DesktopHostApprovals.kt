package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.simulator.launch.sandbox.HostApprovals
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `--host-approval`: the sandboxed app's hosts off `--allow-host`, decided for this session by
 * whoever is there, instead of refused.
 * - **`ask`**: the person, in a dialog, the first time the app connects to each host; an agent on
 *   the control channel is told too (a `hostRequest` event) and may answer first.
 * - **`agent`**: only the agent: a `hostRequest` event, answered with the `hosts` command.
 *
 * Either way the app's connection waits ([HostApprovals.waitMs]) for the answer, a grant lasts the
 * session and covers the host's subdomains, and the `hosts` command lists and changes decisions.
 */
internal class DesktopHostApprovals(
  val mode: String,
  private val host: DesktopHost,
  private val appName: () -> String,
  /** The agent's stdout (`--control stdio`); null for none. */
  private val agentOutput: ((String) -> Unit)?,
  waitMs: Long = HostApprovals.DEFAULT_WAIT_MS,
) : AutoCloseable {
  init {
    require(mode in MODES) { "--host-approval is ${MODES.joinToString(" or ")}, not $mode" }
  }

  /** One dialog at a time, off the proxy's threads: the app's connections wait, not the shell. */
  private val dialogs = Executors.newSingleThreadExecutor { r ->
    Thread(r, "desktop-host-approval").apply { isDaemon = true }
  }

  val approvals = HostApprovals(onRequest = ::onRequest, waitMs = waitMs)

  private fun onRequest(request: HostApprovals.Request) {
    agentOutput?.invoke(
      buildJsonObject {
        put("event", "hostRequest")
        put("host", request.host)
        put("port", request.port)
        put("mode", mode)
      }
        .toString(),
    )
    when (mode) {
      ASK ->
        dialogs.execute {
          // Answered meanwhile (by the agent): nothing to ask.
          if (approvals.decisions[request.host]?.state != HostApprovals.State.PENDING) {
            return@execute
          }
          // Interrupted by close (the shell ending): the host stays pending, unanswered.
          val yes =
            runCatching {
              host.choose(
                "Network",
                listOf(
                  "${appName()} wants to connect to ${request.host}",
                  "Allow it for this session?",
                ),
                yes = "Allow",
                no = "Block",
              )
            }
              .getOrNull() ?: return@execute
          if (approvals.decisions[request.host]?.state != HostApprovals.State.PENDING) {
            return@execute
          }
          if (yes) {
            approvals.grant(request.host, by = "person")
            host.notice("Allowed ${request.host} for this session")
          } else {
            approvals.deny(request.host, by = "person")
            host.notice("Blocked ${request.host} for this session")
          }
        }
      AGENT -> host.notice("Waiting for the agent to allow ${request.host}")
    }
  }

  /**
   * The `hosts` command: `allow`, `deny` and `forget` each take a host or a list of them (`allow`
   * covers subdomains), applied in that order; the answer lists every host decided or waiting, with
   * the proxy's counts from [proxy].
   */
  fun command(json: JsonObject, proxy: SandboxProxy?): JsonObject {
    // Always the agent's: the person answers in the dialog, which no command can claim to be.
    val by = "agent"
    hostsOf(json["allow"]).forEach { approvals.grant(it, by) }
    hostsOf(json["deny"]).forEach { approvals.deny(it, by) }
    hostsOf(json["forget"]).forEach(approvals::forget)
    return describe(proxy)
  }

  fun describe(proxy: SandboxProxy?): JsonObject = buildJsonObject {
    put("mode", mode)
    put("waitMs", approvals.waitMs)
    val stats = proxy?.hosts.orEmpty()
    put(
      "hosts",
      buildJsonObject {
        for ((name, decision) in approvals.decisions.toSortedMap()) {
          put(
            name,
            buildJsonObject {
              put("state", decision.state.name.lowercase())
              decision.by?.let { put("by", it) }
              decision.port?.let { put("port", it) }
              stats[name]?.let {
                put("connections", it.connections)
                put("refused", it.refused)
              }
            },
          )
        }
      },
    )
  }

  override fun close() {
    dialogs.shutdownNow()
  }

  companion object {
    const val ASK = "ask"
    const val AGENT = "agent"
    val MODES = listOf(ASK, AGENT)

    private fun hostsOf(value: JsonElement?): List<String> =
      when (value) {
        null -> emptyList()
        is JsonArray ->
          value.map {
            (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
              ?: throw IllegalArgumentException("hosts takes host names, not $it")
          }
        is JsonPrimitive ->
          listOf(
            value.takeIf(JsonPrimitive::isString)?.content
              ?: throw IllegalArgumentException("hosts takes host names, not $value"),
          )
        else -> throw IllegalArgumentException("hosts takes host names, not $value")
      }
  }
}
