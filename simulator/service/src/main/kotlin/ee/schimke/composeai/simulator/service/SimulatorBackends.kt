package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.AppSimulatorAglose
import ee.schimke.composeai.simulator.launch.AppSimulatorApksim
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
  /** The devices it can be ([SimulatorDevice.id]), one a session but for [pairs]. */
  val devices: List<String>,
  /** The one API level it runs. */
  val sdk: Int,
  /** Whether a session of it can also be a phone and a watch, paired. */
  val pairs: Boolean = false,
  /**
   * Whether a session of it hands out its app's data and screen, and starts from such: what kept
   * data, a session that sleeps and a handoff need. The others start afresh.
   */
  val restores: Boolean = false,
  /** Whether it shows a watch face without code of its own, in the Watch Face Format. */
  val formatFaces: Boolean = false,
  /** Why it cannot run here now, in a few words; null when it can. */
  val unavailable: String? = null,
)

/** What can be named to run an app: a [SimulatorBackendV1.id], or the simulator itself. */
object SimulatorBackends {
  /** The simulator, asked for by name: whatever the default is, this session runs on it. */
  const val SIMULATOR = "simulator"

  /** What a default may name. Whether it can run here is for each start to find out. */
  val DEFAULTS = listOf(SIMULATOR, AppSimulatorAglose.ID, AppSimulatorApksim.ID)

  /** What [backend] lacks to set a device up with [command], or null when it has it all. */
  fun lacks(backend: String, command: String, arguments: JsonObject): String? =
    when (backend) {
      AppSimulatorAglose.ID -> AppSimulatorAglose.lacks(command, arguments)
      else -> "`$command`"
    }

  /** Whether [backend] cannot be [display]: every watch of apksim's is round. */
  fun lacks(backend: String, display: SimulatorDeviceProfile): Boolean =
    backend == AppSimulatorAglose.ID && display.device == SimulatorDevice.WATCH && !display.round

  /** The events of [SimulatorResponders.EVENTS] that [backend] sends. */
  fun events(backend: String): Set<String> =
    if (backend == AppSimulatorAglose.ID) setOf("rfcomm") else emptySet()
}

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
