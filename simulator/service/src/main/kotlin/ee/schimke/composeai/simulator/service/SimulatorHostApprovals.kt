package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.sandbox.HostApprovals
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A session's hosts decided while it runs, for an app whose config asks (`hostApproval`): the
 * `hostRequest` event its jail's proxy sends when the app first reaches a host off `allowHosts`,
 * and the `hosts` command that answers it. The service lets only the operator tier send `hosts`
 * ([SimulatorControlPolicy]) and records each allowed host for the egress proxy first
 * ([SimulatorEgressGrants]).
 */
object SimulatorHostApprovals {
  const val COMMAND = "hosts"
  const val EVENT = "hostRequest"

  /** `allow`, `deny` and `forget`, as the control policy keeps them. */
  val ARGUMENTS = listOf("allow", "deny", "forget")

  fun requestEvent(request: HostApprovals.Request): JsonObject = buildJsonObject {
    put("event", EVENT)
    put("host", request.host)
    put("port", request.port)
  }

  /** The hosts [command] names under [key]: one, or a list. */
  fun hosts(command: JsonObject, key: String): List<String> =
    when (val value: JsonElement? = command[key]) {
      null -> emptyList()
      is JsonArray -> value.map { (it as JsonPrimitive).content }
      is JsonPrimitive -> listOf(value.content)
      else -> throw SimulatorCommandException("hosts $key takes a host or a list of them")
    }

  /**
   * Applies [command]'s `allow`, `deny` and `forget`, in that order, as the agent's, and answers
   * with every host asked about or decided this session.
   */
  fun command(approvals: HostApprovals, command: JsonObject): JsonObject {
    try {
      hosts(command, "allow").forEach { approvals.grant(it, by = "operator") }
      hosts(command, "deny").forEach { approvals.deny(it, by = "operator") }
      hosts(command, "forget").forEach(approvals::forget)
    } catch (e: IllegalArgumentException) {
      throw SimulatorCommandException(e.message ?: "$e")
    }
    return describe(approvals)
  }

  fun describe(approvals: HostApprovals): JsonObject = buildJsonObject {
    put("waitMs", approvals.waitMs)
    put(
      "hosts",
      buildJsonObject {
        for ((host, decision) in approvals.decisions.toSortedMap()) {
          put(
            host,
            buildJsonObject {
              put("state", decision.state.name.lowercase())
              decision.by?.let { put("by", it) }
              decision.port?.let { put("port", it) }
            },
          )
        }
      },
    )
  }
}
