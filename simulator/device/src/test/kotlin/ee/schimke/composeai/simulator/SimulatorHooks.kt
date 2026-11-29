package ee.schimke.composeai.simulator

import org.json.JSONArray
import org.json.JSONObject

/**
 * A stand-in for `:simulator-core`'s `SimulatorHooks`, found by the same name: it records the
 * commands it is given and answers `usb` as the simulator does, a list of the attached devices.
 */
object SimulatorHooks {
  val commands = mutableListOf<JSONObject>()
  private val attached = mutableListOf<String>()

  fun reset() {
    commands.clear()
    attached.clear()
  }

  @JvmStatic
  fun command(json: String): String {
    val c = JSONObject(json)
    commands += c
    val result =
      when (c.getString("cmd")) {
        "usb" -> {
          when (c.optString("op", "status")) {
            "attach" -> attached += "/dev/bus/usb/001/%03d".format(attached.size + 2)
            "detach" ->
              if (!attached.remove(c.optString("device", attached.lastOrNull()))) {
                return fail("no USB device attached matches $c")
              }
          }
          val devices = JSONArray()
          attached.forEach { devices.put(JSONObject().put("device", it)) }
          JSONObject().put("devices", devices)
        }
        "fail" -> return fail("java.lang.IllegalArgumentException: no")
        else -> JSONObject()
      }
    return JSONObject().put("ok", true).put("result", result).toString()
  }

  private fun fail(error: String) = JSONObject().put("ok", false).put("error", error).toString()
}
