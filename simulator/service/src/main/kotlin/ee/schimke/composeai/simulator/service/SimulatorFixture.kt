package ee.schimke.composeai.simulator.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * An app's test devices and data: the state every session of it starts in, as `android-simulator
 * --state` sets it up. Bluetooth headphones connected, a BLE heart-rate monitor advertising with
 * its GATT service, the battery at 9%, a location fix.
 *
 * The document is the simulator's own format: every key but [DEVICES] is a control command, and its
 * value that command's arguments (one object, or a list applied in order), so there is nothing new
 * to learn and a fixture written for the CLI works here:
 * ```json
 * {
 *   "battery": {"level": 9},
 *   "bluetooth": [
 *     {"op": "connect", "address": "00:11:22:33:44:55", "name": "Pixel Buds", "battery": 80},
 *     {"op": "advertise", "address": "C0:FF:EE:00:00:01", "name": "HRM",
 *      "serviceUuids": ["180D"], "gatt": {"services": [{"uuid": "180D", "characteristics": [
 *        {"uuid": "2A37", "properties": ["notify"], "value": "0048"}]}]}}
 *   ],
 *   "devices": {"watch": {"battery": {"level": 15}}}
 * }
 * ```
 *
 * Every step is checked by [SimulatorControlPolicy] at operator level, exactly as if the operator
 * had sent it, and only commands in [COMMANDS] may be steps: device state, never input or anything
 * that reads the screen. A fixture is applied once each device's simulator is up and before the
 * session goes live, on every start, a woken hibernated session included, since a new simulator
 * starts with none of it.
 *
 * The [LAUNCH_COMMANDS] are the exception: an app may ask about them once, as it starts, so they
 * are the simulator's launch state, there before the app's first line runs. They hold for the whole
 * session, so not under [DEVICES].
 */
object SimulatorFixture {
  /** Per-device sections: `{"devices": {"watch": {…}}}`, applied after the shared ones. */
  const val DEVICES = "devices"

  /** The commands a fixture may hold: the device's state, as a test sets it up. */
  val COMMANDS: Set<String> =
    setOf(
      "bluetooth",
      "battery",
      "location",
      "network",
      "permissions",
      "notification",
      "dataLayer",
      "timezone",
      "fontScale",
      "qualifiers",
      "clipboard",
    )

  /** The commands set before the app starts ([Parsed.Ok.launchState]). */
  val LAUNCH_COMMANDS: Set<String> = setOf("genai")

  /** The launch state's JSON: it is on each simulator's command line. */
  const val MAX_LAUNCH_BYTES = 32 * 1024

  /** Steps in a fixture, across every section and device. */
  const val MAX_STEPS = 64

  /** The fixture's JSON, as stored. */
  const val MAX_BYTES = 64 * 1024

  /** One command to run on one device, already checked and rebuilt by the policy. */
  data class Step(
    val device: SimulatorDevice,
    val decision: SimulatorControlPolicy.Decision.Allowed,
  )

  sealed interface Parsed {
    /**
     * @property launchState the [LAUNCH_COMMANDS]' arguments by command, as `--state` takes them;
     *   null for none.
     */
    data class Ok(val steps: List<Step>, val launchState: JsonObject? = null) : Parsed {
      /** Every command of it, launch state and steps, with its arguments. */
      fun commands(): List<Pair<String, JsonObject>> =
        launchState.orEmpty().map { (cmd, arguments) -> cmd to (arguments as JsonObject) } +
          steps.map { it.decision.cmd to JsonObject(it.decision.command - "cmd" - "device") }
    }

    data class Invalid(val reason: String) : Parsed
  }

  /**
   * [fixture]'s steps for a session running [devices], in order: each device's shared sections,
   * then its own. A step that names a device the session lacks is skipped (one fixture serves an
   * app's phone, watch and paired sessions); anything else wrong makes the fixture [Invalid].
   */
  fun steps(fixture: JsonObject, devices: List<SimulatorDevice>): Parsed {
    if (fixture.toString().length > MAX_BYTES) {
      return Parsed.Invalid("the fixture is larger than ${MAX_BYTES / 1024} KB")
    }
    val perDevice = fixture[DEVICES]
    if (perDevice != null && perDevice !is JsonObject) {
      return Parsed.Invalid("\"$DEVICES\" is an object of device ids")
    }
    val own = (perDevice as? JsonObject).orEmpty()
    for (key in own.keys) {
      if (SimulatorDevice.of(key) == null) {
        return Parsed.Invalid("\"$DEVICES\" has no device \"$key\"")
      }
    }
    val launchState =
      try {
        launchState(JsonObject(fixture.filterKeys { it in LAUNCH_COMMANDS }))
      } catch (e: IllegalArgumentException) {
        return Parsed.Invalid(e.message.orEmpty())
      }
    val steps = mutableListOf<Step>()
    for (device in devices) {
      val sections =
        listOf(fixture - DEVICES - LAUNCH_COMMANDS) +
          listOfNotNull(
            own[device.id]?.let {
              it as? JsonObject
                ?: return Parsed.Invalid("\"$DEVICES\".\"${device.id}\" is an object")
            },
          )
      for (section in sections) {
        for ((cmd, value) in section) {
          if (cmd in LAUNCH_COMMANDS) {
            return Parsed.Invalid("\"$cmd\" is set for the whole session, not under \"$DEVICES\"")
          }
          if (cmd !in COMMANDS) {
            return Parsed.Invalid(
              "\"$cmd\" is not a fixture command; a fixture sets ${(COMMANDS + LAUNCH_COMMANDS).sorted()}",
            )
          }
          val each: List<JsonElement> =
            when (value) {
              is JsonArray -> value
              is JsonObject -> listOf(value)
              else -> return Parsed.Invalid("\"$cmd\" is an object or a list of them")
            }
          for (args in each) {
            val obj = args as? JsonObject ?: return Parsed.Invalid("\"$cmd\" steps are objects")
            if ("device" in obj) {
              return Parsed.Invalid(
                "\"$cmd\": a step names its device by where it is, under \"$DEVICES\"",
              )
            }
            val message = JsonObject(obj + ("cmd" to JsonPrimitive(cmd)))
            when (
              val decision =
                SimulatorControlPolicy.check(
                  JsonObject(message + ("device" to JsonPrimitive(device.id))),
                  devices,
                  SimulatorControlPolicy.Tier.OPERATOR,
                )
            ) {
              is SimulatorControlPolicy.Decision.Allowed -> steps += Step(device, decision)
              is SimulatorControlPolicy.Decision.Refused -> return Parsed.Invalid(decision.reason)
            }
            if (steps.size > MAX_STEPS) {
              return Parsed.Invalid("a fixture has at most $MAX_STEPS steps")
            }
          }
        }
      }
    }
    return Parsed.Ok(steps, launchState)
  }

  /**
   * [given] checked and rebuilt by the policy, or null when it is empty. Throws
   * [IllegalArgumentException], saying why, for one that cannot be used.
   */
  internal fun launchState(given: JsonObject): JsonObject? {
    if (given.isEmpty()) return null
    val state = given.mapValues { (cmd, value) ->
      require(cmd in LAUNCH_COMMANDS) { "\"$cmd\" is not launch state" }
      val args = requireNotNull(value as? JsonObject) { "\"$cmd\" is an object" }
      // Dropped by the policy, which would leave the app with a model that never answers.
      require("endpoint" !in args) {
        "\"$cmd\": the server, not a fixture, names the model's endpoint (SIM_GENAI_URL)"
      }
      require("op" !in args) { "\"$cmd\": a fixture sets state, and has no \"op\"" }
      val device = SimulatorDevice.PHONE
      val message = args + mapOf("cmd" to JsonPrimitive(cmd), "device" to JsonPrimitive(device.id))
      when (
        val decision =
          SimulatorControlPolicy.check(
            JsonObject(message),
            listOf(device),
            SimulatorControlPolicy.Tier.OPERATOR,
          )
      ) {
        is SimulatorControlPolicy.Decision.Allowed ->
          JsonObject(decision.command - "cmd" - "device")
        is SimulatorControlPolicy.Decision.Refused ->
          throw IllegalArgumentException(decision.reason)
      }
    }
    return JsonObject(state).also {
      require(it.toString().length <= MAX_LAUNCH_BYTES) {
        "${LAUNCH_COMMANDS.sorted()} hold at most ${MAX_LAUNCH_BYTES / 1024} KB"
      }
    }
  }

  /**
   * Why [fixture] cannot be stored, or null: it is checked as for a paired session, so every
   * section, the watch's and the phone's, is valid wherever it applies.
   */
  fun problem(fixture: JsonObject): String? =
    (steps(fixture, SimulatorMode.PAIRED.devices) as? Parsed.Invalid)?.reason
}
