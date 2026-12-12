package ee.schimke.composeai.simulator.sysui

import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The named values [StatusBarDocument] draws, from the device's world: its `battery`, `network` and
 * `clock` parts (`sim-sysui/1`'s `deviceState`, null before an app set one) and how many
 * notifications the bar marks. What each means is what each app's simulator makes of the same part
 * (`QuickSettings.state`, `DeviceClock`), so the bar the host draws and the one an app would have
 * drawn agree.
 */
object StatusBarValues {

  /**
   * The values, at the host's [nowMillis]. [is24Hour] is the device's clock format as its app
   * resolves it (a forced one, else its locale's); [dark] asks for dark icons, for an app whose
   * status bar is light.
   */
  fun of(
    battery: JsonObject?,
    network: JsonObject?,
    clock: JsonObject?,
    notifications: Int,
    nowMillis: Long = System.currentTimeMillis(),
    is24Hour: Boolean = false,
    dark: Boolean = false,
  ): Map<String, RcNamedValue> {
    val airplane = network.flag("airplane")
    val plugged = battery.string("plugged")?.let { it != "none" } ?: false
    // As BatteryManager.isCharging: a charger in, unless a forced status says otherwise.
    val charging =
      when (battery.string("status")) {
        "charging" -> true
        "discharging",
        "not-charging",
        "unknown" -> false
        else -> plugged
      }
    return mapOf(
      StatusBarDocument.TIME to RcNamedValue.Text(time(clock, nowMillis, is24Hour)),
      StatusBarDocument.BATTERY to RcNamedValue.FloatValue((battery.int("level") ?: 100).toFloat()),
      StatusBarDocument.CHARGING to RcNamedValue.BooleanValue(charging),
      // The default network is Wi-Fi when the radio is on and associated, and Wi-Fi is the mode.
      StatusBarDocument.WIFI to
        RcNamedValue.BooleanValue(
          !airplane &&
            network.flag("wifi") &&
            network.flag("associated") &&
            network.string("mode") == "wifi",
        ),
      // The mobile network is up when it is what the device is connected through.
      StatusBarDocument.CELLULAR to
        RcNamedValue.BooleanValue(
          !airplane && network.flag("data") && network.string("mode") == "cellular",
        ),
      StatusBarDocument.AIRPLANE to RcNamedValue.BooleanValue(airplane),
      StatusBarDocument.NOTIFICATIONS to RcNamedValue.FloatValue(notifications.toFloat()),
      StatusBarDocument.DARK to RcNamedValue.BooleanValue(dark),
    )
  }

  /**
   * The bar's time: the device's wall clock, set `wallMillis` at the host's `at` and running at
   * `rate` from there unless `frozen`, in its zone, `HH:mm` when [is24Hour] or `h:mm`.
   */
  fun time(clock: JsonObject?, nowMillis: Long, is24Hour: Boolean): String {
    val set = clock?.long("wallMillis")
    val wall =
      when {
        set == null -> nowMillis
        clock.flag("frozen") -> set
        else -> {
          val at = clock.long("at") ?: nowMillis
          val rate = (clock?.get("rate") as? JsonPrimitive)?.doubleOrNull ?: 1.0
          set + ((nowMillis - at) * rate).toLong()
        }
      }
    val zone =
      clock.string("timeZone")?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        ?: ZoneId.systemDefault()
    val pattern = if (is24Hour) "HH:mm" else "h:mm"
    return DateTimeFormatter.ofPattern(pattern).format(Instant.ofEpochMilli(wall).atZone(zone))
  }

  private fun JsonObject?.prim(name: String): JsonPrimitive? = this?.get(name) as? JsonPrimitive

  private fun JsonObject?.string(name: String): String? =
    prim(name)?.takeIf { it.isString }?.content

  private fun JsonObject?.bool(name: String): Boolean? = prim(name)?.booleanOrNull

  private fun JsonObject?.flag(name: String): Boolean = bool(name) ?: false

  private fun JsonObject?.int(name: String): Int? = prim(name)?.intOrNull

  private fun JsonObject?.long(name: String): Long? = prim(name)?.longOrNull
}
