package ee.schimke.composeai.cli.simulator

import java.nio.file.Files
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** apksim device profiles for displays it has no built-in one for, from Android qualifiers. */
internal object ApksimProfiles {
  /**
   * apksim's `--profile`: [profile], or a file of it with [qualifiers]' display; null for neither.
   */
  fun of(profile: String?, qualifiers: String?): String? {
    if (qualifiers == null) return profile
    val json = json(profile ?: "phone", qualifiers)
    val file = Files.createTempFile("apksim-profile-", ".json").toFile()
    file.deleteOnExit()
    file.writeText(json.toString())
    return file.path
  }

  /**
   * The profile's fields that differ from apksim's defaults: the display, and the kind of device.
   */
  internal fun json(profile: String, qualifiers: String): JsonObject {
    val parts = qualifiers.split('-')
    fun dp(axis: Char): Int =
      parts
        .firstNotNullOfOrNull { Regex("$axis(\\d+)dp").matchEntire(it) }
        ?.groupValues
        ?.get(1)
        ?.toInt()
        ?: throw IllegalArgumentException("--qualifiers needs a width and height: $qualifiers")
    val density =
      parts.firstNotNullOfOrNull {
        DENSITIES[it] ?: DPI.matchEntire(it)?.groupValues?.get(1)?.toInt()
      } ?: DENSITIES.getValue("mdpi")
    val device = DEVICE_TYPES[profile]
    return buildJsonObject {
      put("name", "$profile-custom")
      device?.let { (type, characteristics) ->
        put("deviceType", type)
        put("characteristics", characteristics)
      }
      put("width", dp('w') * density / 160)
      put("height", dp('h') * density / 160)
      put("densityDpi", density)
      if ("round" in parts) put("round", true)
      if ("night" in parts || device != null) put("night", true)
    }
  }

  private val DPI = Regex("(\\d+)dpi")
  private val DENSITIES =
    mapOf(
      "ldpi" to 120,
      "mdpi" to 160,
      "tvdpi" to 213,
      "hdpi" to 240,
      "xhdpi" to 320,
      "xxhdpi" to 480,
      "xxxhdpi" to 640,
    )
  /** The built-in profiles that are not a phone: their `deviceType` and `characteristics`. */
  private val DEVICE_TYPES =
    mapOf(
      "wear" to ("wear" to "watch,nosdcard"),
      "tv" to ("tv" to "tv"),
      "auto" to ("auto" to "automotive"),
    )
}
