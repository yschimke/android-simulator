package ee.schimke.composeai.simulator.service

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Something other than the simulator that can run an app here, chosen with a start request's
 * `backend`: what is known of it before it runs. What it can do is its own to say, once it does
 * ([SimulatorCapabilities]).
 */
@Serializable
data class SimulatorBackendV1(
  val id: String,
  val label: String,
  /** One line for whoever chooses it: what it is, and what it lacks. */
  val summary: String,
  /** The devices it can be ([SimulatorDevice.id]), one a session. */
  val devices: List<String>,
  /** The one API level it runs. */
  val sdk: Int,
  /** Why it cannot run here now, in a few words; null when it can. */
  val unavailable: String? = null,
)

/**
 * What a running backend answers, from its `ready` event's `capabilities`: a backend that sends
 * none, as the simulator, answers every command.
 */
data class SimulatorCapabilities(
  val commands: Set<String>,
  /** What a person finds missing, in words to show them. */
  val limits: List<String> = emptyList(),
) {
  companion object {
    /** [event]'s capabilities, or null when it names none. */
    fun of(event: JsonObject): SimulatorCapabilities? {
      val given = event["capabilities"] as? JsonObject ?: return null
      fun strings(key: String): List<String>? =
        (given[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
      return SimulatorCapabilities(
        strings("commands")?.toSet() ?: return null,
        strings("limits").orEmpty(),
      )
    }
  }
}
