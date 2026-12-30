package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AgloseGoogle.Companion.play
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Play services' location (`gmsLocation`): where the device is, what its person does and the app's
 * geofences. apksim has one location for the platform and Play services, a fix each second.
 */
internal class AgloseGmsLocation(private val app: () -> AgloseApp) {
  /** The place to go back to while the location is taken away. */
  private var away: Pair<String, String>? = null
  private var available = true
  private var enabled = true

  fun started() {
    away = null
    available = true
    enabled = true
  }

  fun handle(request: JsonObject): JsonObject {
    val lat = number(request, "lat")
    val lng = number(request, "lng") ?: number(request, "lon")
    val activity = request.string("activity")?.lowercase()
    val confidence = number(request, "confidence")?.toInt()
    val geofence = request.string("geofence")
    val transition = request.string("transition")?.lowercase()
    val action = request.string("action")
    require(action == null || action == "clear") {
      "gmsLocation: the aglose backend's `action` is clear, not $action"
    }
    require((lat == null) == (lng == null)) { "gmsLocation: `lat` and `lng` go together" }
    require(confidence == null || activity != null) { "gmsLocation: `confidence` is `activity`'s" }
    require(transition == null || geofence != null) { "gmsLocation: `transition` is `geofence`'s" }
    val doing = activity?.let { ALIASES[it] ?: it }

    val was = available && enabled
    if (action == "clear") {
      act("gms-location activity auto")
      available = true
    }
    request.boolean("available")?.let { available = it }
    // A fix switches the location on again, so there is none while it is off.
    val on = request.boolean("settingsEnabled") ?: (enabled || action == "clear")
    if (was && !(available && on)) takeAway()
    if (on != enabled || "settingsEnabled" in request) switch(on)
    enabled = on
    if (lat != null) away = "$lat" to "$lng"
    if (available && enabled && (lat != null || !was)) giveBack(replace = lat != null)
    doing?.let { act("gms-location activity $it${confidence?.let { c -> " $c" }.orEmpty()}") }
    geofence?.let { act("gms-location geofence $it ${transition ?: "enter"}") }
    return state(triggered = geofence != null)
  }

  private fun state(triggered: Boolean): JsonObject {
    val status = act("gms-location")
    val fix = fix(status)
    fun count(name: String) =
      Regex("(?:^| )$name=(\\d+)").find(status)?.groupValues?.get(1)?.toInt() ?: 0
    return buildJsonObject {
      put("available", fix != null)
      put("settingsEnabled", app().shell(MODE_GET).trim() != "0")
      fix?.let { (lat, lng) ->
        put(
          "lastLocation",
          buildJsonObject {
            put("lat", lat.toDouble())
            put("lng", lng.toDouble())
          },
        )
      }
      Regex("(?:^| )activity=(\\w+)").find(status)?.let {
        put("activity", it.groupValues[1].uppercase())
      }
      put("activityConfidence", count("confidence"))
      put("listeners", count("updates"))
      put(
        "geofences",
        JsonArray(
          FENCE.findAll(status.substringAfter("geofences=[", "").removeSuffix("]"))
            .map { it.destructured }
            .map { (id, lat, lng, radius, where) ->
              buildJsonObject {
                put("id", id)
                put("lat", lat.toDouble())
                put("lng", lng.toDouble())
                put("radiusMeters", radius.toDouble())
                put("inside", where == "inside")
              }
            }
            .toList(),
        ),
      )
      if (triggered) put("geofenceTriggered", true)
      put("status", status)
    }
  }

  private fun takeAway() {
    fix()?.let { away = it }
    act("location none")
  }

  /** One that came by the `location` command meanwhile stays, unless this is to [replace] it. */
  private fun giveBack(replace: Boolean) {
    away?.let { (lat, lng) -> if (replace || fix() == null) act("location $lat $lng") }
    away = null
  }

  private fun switch(on: Boolean) {
    app().shell(MODE_PUT + if (on) "3" else "0")
  }

  /** What Play services has; the `location` command still says the last fix once it is gone. */
  private fun fix(status: String = act("gms-location")): Pair<String, String>? =
    FIX.find(status)?.destructured?.let { (lat, lng) -> lat to lng }

  private fun act(line: String): String =
    if (line.startsWith("gms-location")) app().play(line) else app().command(line)

  private fun number(request: JsonObject, field: String): Double? =
    request[field]?.let {
      requireNotNull(it.jsonPrimitive.doubleOrNull) { "gmsLocation: `$field` is a number" }
    }

  companion object {
    val FIELDS =
      setOf("action", "available", "settingsEnabled", "lat", "lng", "lon", "activity") +
        setOf("confidence", "geofence", "transition")

    private val ALIASES =
      mapOf(
        "vehicle" to "in_vehicle",
        "driving" to "in_vehicle",
        "bicycle" to "on_bicycle",
        "cycling" to "on_bicycle",
      )
    private val MODE_GET = listOf("settings", "get", "secure", "location_mode")
    private val MODE_PUT = listOf("settings", "put", "secure", "location_mode")
    private val FIX = Regex("""(?:^| )location=(-?[\d.E-]+),(-?[\d.E-]+)""")
    private val FENCE =
      Regex(
        """(?:^|, )(.*?) @(-?[\d.E-]+),(-?[\d.E-]+) r=([\d.E]+) (inside|outside|unknown)(?=, |$)""",
      )
  }
}
