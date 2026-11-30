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
    data class Ok(val steps: List<Step>) : Parsed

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
    val steps = mutableListOf<Step>()
    for (device in devices) {
      val sections =
        listOf(fixture - DEVICES) +
          listOfNotNull(
            own[device.id]?.let {
              it as? JsonObject
                ?: return Parsed.Invalid("\"$DEVICES\".\"${device.id}\" is an object")
            },
          )
      for (section in sections) {
        for ((cmd, value) in section) {
          if (cmd !in COMMANDS) {
            return Parsed.Invalid(
              "\"$cmd\" is not a fixture command; a fixture sets ${COMMANDS.sorted()}",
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
    return Parsed.Ok(steps)
  }

  /**
   * Why [fixture] cannot be stored, or null: it is checked as for a paired session, so every
   * section, the watch's and the phone's, is valid wherever it applies.
   */
  fun problem(fixture: JsonObject): String? =
    (steps(fixture, SimulatorMode.PAIRED.devices) as? Parsed.Invalid)?.reason
}
