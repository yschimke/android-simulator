package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The desktop's own data, for the desk clock's watch: the host's battery, the weather where the
 * host is, and its time zone and clock format. The watch gets them as a watch gets its phone's:
 * through the simulator's `battery`, `weather` and `clock` commands (which Watch Face Format's
 * `[BATTERY_PERCENT]` and `[WEATHER.*]` read) and as complications ([DeskClockComplications]).
 */
internal object HostData {

  /** The host's battery: [level] 0 to 100, and whether it is on mains power. */
  data class Battery(val level: Int, val charging: Boolean)

  /** This host's battery, or null without one (a desktop) or when it cannot be read. */
  fun battery(os: DesktopOs = DesktopOs.of()): Battery? = runCatching {
    when (os) {
      DesktopOs.LINUX -> linuxBattery(File("/sys/class/power_supply"))
      DesktopOs.MAC -> run(listOf("pmset", "-g", "batt"))?.let(::parsePmset)
      DesktopOs.WINDOWS ->
        run(
            listOf(
              "powershell",
              "-NoProfile",
              "-NonInteractive",
              "-Command",
              "\$b = Get-CimInstance Win32_Battery | Select-Object -First 1; " +
                "if (\$b) { \"\$(\$b.EstimatedChargeRemaining) \$(\$b.BatteryStatus)\" }",
            ),
          )
          ?.let(::parseWindowsBattery)
    }
  }
    .getOrNull()

  /**
   * The first `Battery` in [powerSupply] (`/sys/class/power_supply`): its `capacity`, and charging
   * when its `status` says so or a `Mains` supply is online.
   */
  fun linuxBattery(powerSupply: File): Battery? {
    val supplies = powerSupply.listFiles().orEmpty().sortedBy { it.name }
    fun read(dir: File, name: String) = File(dir, name).takeIf { it.isFile }?.readText()?.trim()
    val battery =
      supplies.firstOrNull { read(it, "type") == "Battery" && read(it, "capacity") != null }
        ?: return null
    val level = read(battery, "capacity")?.toIntOrNull() ?: return null
    val status = read(battery, "status").orEmpty()
    val mains = supplies.any { read(it, "type") == "Mains" && read(it, "online") == "1" }
    return Battery(
      level.coerceIn(0, 100),
      status == "Charging" || status == "Full" || mains,
    )
  }

  /** `pmset -g batt`: `… 'AC Power'` / `'Battery Power'`, then `-InternalBattery-0 … 87%; …`. */
  fun parsePmset(output: String): Battery? {
    val level =
      Regex("""(\d{1,3})%""").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    if (!output.contains("InternalBattery")) return null
    return Battery(level.coerceIn(0, 100), output.contains("'AC Power'"))
  }

  /** `<EstimatedChargeRemaining> <BatteryStatus>`: status 2 is on AC, 6 to 9 charging. */
  fun parseWindowsBattery(output: String): Battery? {
    val parts = output.trim().split(Regex("\\s+"))
    val level = parts.getOrNull(0)?.toIntOrNull() ?: return null
    val status = parts.getOrNull(1)?.toIntOrNull() ?: 0
    return Battery(level.coerceIn(0, 100), status == 2 || status in 6..9)
  }

  // ---- time ------------------------------------------------------------------------------------

  /** Whether [locale] writes the time with a 24-hour clock (no AM/PM in its short time). */
  fun is24Hour(locale: Locale = Locale.getDefault(Locale.Category.FORMAT)): Boolean {
    val pattern =
      java.time.format.DateTimeFormatterBuilder.getLocalizedDateTimePattern(
        null,
        java.time.format.FormatStyle.SHORT,
        java.time.chrono.IsoChronology.INSTANCE,
        locale,
      )
    return 'a' !in pattern && 'B' !in pattern
  }

  /** Whether [locale] reads temperatures in Fahrenheit: the US and a few others do. */
  fun fahrenheit(locale: Locale = Locale.getDefault(Locale.Category.FORMAT)): Boolean =
    locale.country in setOf("US", "BS", "BZ", "KY", "PW", "LR", "FM", "MH")

  /**
   * A place to ask the weather for when none is given: the city of the host's time zone
   * (`Europe/London` → London, `America/New_York` → New York). Null for a zone with no city (`UTC`,
   * `Etc/GMT+1`).
   */
  fun placeOfZone(zone: ZoneId = ZoneId.systemDefault()): String? {
    val id = zone.id
    if ('/' !in id || id.startsWith("Etc/") || id.startsWith("SystemV/")) return null
    return id.substringAfterLast('/').replace('_', ' ').takeIf { it.isNotBlank() }
  }

  private fun run(command: List<String>): String? {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val text = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(5, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      return null
    }
    return text.takeIf { process.exitValue() == 0 }
  }
}

/**
 * The weather from [Open-Meteo](https://open-meteo.com): free, no key, no account, for
 * non-commercial use (its terms). The place is geocoded once with its geocoding API, then the
 * forecast is fetched every [REFRESH]. Its answers become the simulator's `weather` command
 * ([command]): current conditions, the next hours and the next days.
 *
 * The free tier is limited per IP address; an answer of `{"error": true, "reason": …}` is an
 * [OpenMeteo.Unavailable], and the caller keeps the last report and tries again later.
 */
internal class OpenMeteo(
  /** `https://api.open-meteo.com`; a test's stub otherwise. */
  private val forecastBase: String = BASE_URL,
  private val geocodingBase: String = GEOCODING_URL,
  private val fetch: (String) -> String = ::httpGet,
) {

  class Unavailable(message: String) : Exception(message)

  data class Place(val name: String, val latitude: Double, val longitude: Double)

  /** One forecast, in the unit it was asked for. */
  data class Report(
    val place: Place,
    val fahrenheit: Boolean,
    val temperature: Double,
    /** A WMO weather code (Open-Meteo's `weather_code`). */
    val code: Int,
    val isDay: Boolean,
    val high: Double,
    val low: Double,
    val precipitation: Int,
    val uvIndex: Int,
    val sunrise: LocalDateTime?,
    val sunset: LocalDateTime?,
    val hours: List<Hour>,
    val days: List<Day>,
    val zone: ZoneId?,
  ) {
    val condition: String
      get() = condition(code, isDay)

    val unit: String
      get() = if (fahrenheit) "°F" else "°C"
  }

  data class Hour(val temperature: Double, val code: Int, val isDay: Boolean, val uvIndex: Int)

  data class Day(
    val high: Double,
    val low: Double,
    val code: Int,
    val precipitation: Int,
    val uvIndex: Int,
  )

  /** [where] as a place: `<lat>,<lon>`, else a name for the geocoding API (its first match). */
  fun place(where: String): Place {
    LAT_LON.matchEntire(where.trim())?.let { m ->
      return Place(where.trim(), m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
    }
    val url =
      "$geocodingBase/v1/search?name=${URLEncoder.encode(where.trim(), Charsets.UTF_8)}" +
        "&count=1&language=en&format=json"
    val json = parse(fetch(url))
    val first =
      (json["results"] as? JsonArray)?.firstOrNull() as? JsonObject
        ?: throw Unavailable("no place called \"$where\"")
    return Place(
      first.string("name") ?: where,
      first.double("latitude") ?: throw Unavailable("no latitude for $where"),
      first.double("longitude") ?: throw Unavailable("no longitude for $where"),
    )
  }

  fun forecast(place: Place, fahrenheit: Boolean): Report {
    val url =
      "$forecastBase/v1/forecast?latitude=${place.latitude}&longitude=${place.longitude}" +
        "&current=temperature_2m,weather_code,is_day" +
        "&hourly=temperature_2m,weather_code,is_day,uv_index&forecast_hours=$HOURS" +
        "&daily=weather_code,temperature_2m_max,temperature_2m_min," +
        "precipitation_probability_max,uv_index_max,sunrise,sunset&forecast_days=$DAYS" +
        "&timezone=auto" +
        if (fahrenheit) "&temperature_unit=fahrenheit" else ""
    return report(parse(fetch(url)), place, fahrenheit)
  }

  companion object {
    const val BASE_URL = "https://api.open-meteo.com"
    const val GEOCODING_URL = "https://geocoding-api.open-meteo.com"
    /** How often the forecast is asked for: it changes hourly, and the free tier is limited. */
    val REFRESH: Duration = Duration.ofMinutes(30)
    private const val HOURS = 12
    private const val DAYS = 5
    private val LAT_LON = Regex("""(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)""")

    private val JSON = Json { ignoreUnknownKeys = true }

    private fun parse(text: String): JsonObject {
      val json =
        runCatching { JSON.parseToJsonElement(text) as JsonObject }.getOrNull()
          ?: throw Unavailable("not JSON: ${text.take(120)}")
      if (json["error"]?.jsonPrimitive?.booleanOrNull == true) {
        throw Unavailable(json.string("reason") ?: "error")
      }
      return json
    }

    /** A forecast answer as a [Report]. */
    fun report(json: JsonObject, place: Place, fahrenheit: Boolean): Report {
      val current = json["current"] as? JsonObject ?: throw Unavailable("no current weather")
      val daily = json["daily"] as? JsonObject
      val hourly = json["hourly"] as? JsonObject
      fun daily(key: String) = (daily?.get(key) as? JsonArray).orEmpty()
      fun hourly(key: String) = (hourly?.get(key) as? JsonArray).orEmpty()
      fun JsonArray.d(i: Int) = getOrNull(i)?.let { it as? JsonPrimitive }?.doubleOrNull
      fun JsonArray.s(i: Int) = getOrNull(i)?.let { it as? JsonPrimitive }?.contentOrNull
      val temperature = current.double("temperature_2m") ?: throw Unavailable("no temperature")
      val days =
        daily("time").indices.map { i ->
          Day(
            daily("temperature_2m_max").d(i) ?: temperature,
            daily("temperature_2m_min").d(i) ?: temperature,
            daily("weather_code").d(i)?.toInt() ?: 0,
            daily("precipitation_probability_max").d(i)?.toInt() ?: 0,
            daily("uv_index_max").d(i)?.toInt() ?: 0,
          )
        }
      val hours =
        hourly("time").indices.map { i ->
          Hour(
            hourly("temperature_2m").d(i) ?: temperature,
            hourly("weather_code").d(i)?.toInt() ?: 0,
            (hourly("is_day").d(i) ?: 1.0) != 0.0,
            hourly("uv_index").d(i)?.toInt() ?: 0,
          )
        }
      val today = days.firstOrNull()
      return Report(
        place = place,
        fahrenheit = fahrenheit,
        temperature = temperature,
        code = current.double("weather_code")?.toInt() ?: 0,
        isDay = (current.double("is_day") ?: 1.0) != 0.0,
        high = today?.high ?: temperature,
        low = today?.low ?: temperature,
        precipitation = today?.precipitation ?: 0,
        uvIndex = today?.uvIndex ?: 0,
        sunrise = daily("sunrise").s(0)?.let(::localTime),
        sunset = daily("sunset").s(0)?.let(::localTime),
        // Open-Meteo's hourly starts at the current hour: the watch's hours are the ones after.
        hours = hours.drop(1),
        days = days.drop(1),
        zone = json.string("timezone")?.let { runCatching { ZoneId.of(it) }.getOrNull() },
      )
    }

    private fun localTime(text: String): LocalDateTime? = runCatching {
      LocalDateTime.parse(text)
    }
      .getOrNull()

    /**
     * A WMO weather code as the watch's condition (`WatchState`'s names): 0 clear (sunny by day), 1
     * mainly clear, 2 partly cloudy, 3 overcast, 45/48 fog, 51–57 drizzle, 61–67 rain, 71–77 snow,
     * 80–82 showers, 85/86 snow showers, 95–99 thunderstorms.
     */
    fun condition(code: Int, isDay: Boolean): String =
      when (code) {
        0 -> if (isDay) "SUNNY" else "CLEAR"
        1 -> "CLEAR"
        2 -> "PARTLY_CLOUDY"
        3 -> "CLOUDY"
        45,
        48 -> "FOG"
        51,
        53,
        55,
        61,
        80 -> "LIGHT_RAIN"
        63,
        81 -> "RAIN"
        65,
        82 -> "HEAVY_RAIN"
        56,
        57,
        66,
        67 -> "SLEET"
        71,
        85 -> "LIGHT_SNOW"
        73,
        77 -> "SNOW"
        75,
        86 -> "HEAVY_SNOW"
        95,
        96,
        99 -> "THUNDERSTORM"
        else -> "UNKNOWN"
      }

    /** A condition as a short word for a complication's title. */
    fun label(condition: String): String =
      when (condition) {
        "SUNNY" -> "Sunny"
        "CLEAR" -> "Clear"
        "PARTLY_CLOUDY" -> "Partly"
        "CLOUDY" -> "Cloudy"
        "FOG" -> "Fog"
        "LIGHT_RAIN" -> "Drizzle"
        "RAIN" -> "Rain"
        "HEAVY_RAIN" -> "Downpour"
        "SLEET" -> "Sleet"
        "LIGHT_SNOW" -> "Flurries"
        "SNOW" -> "Snow"
        "HEAVY_SNOW" -> "Blizzard"
        "THUNDERSTORM" -> "Storm"
        else -> "Weather"
      }

    /** [report] as the simulator's `weather` command. */
    fun command(report: Report): JsonObject =
      kotlinx.serialization.json.buildJsonObject {
        put("cmd", JsonPrimitive("weather"))
        put("available", JsonPrimitive(true))
        put("condition", JsonPrimitive(report.condition))
        put("isDay", JsonPrimitive(report.isDay))
        put("temperature", JsonPrimitive(report.temperature))
        put("temperatureHigh", JsonPrimitive(report.high))
        put("temperatureLow", JsonPrimitive(report.low))
        put("temperatureUnit", JsonPrimitive(if (report.fahrenheit) "F" else "C"))
        put("chanceOfPrecipitation", JsonPrimitive(report.precipitation))
        put("uvIndex", JsonPrimitive(report.uvIndex))
        put("lastUpdatedText", JsonPrimitive(report.place.name))
        put(
          "hours",
          JsonArray(
            report.hours.mapIndexed { i, h ->
              JsonObject(
                mapOf(
                  "hour" to JsonPrimitive(i + 1),
                  "condition" to JsonPrimitive(condition(h.code, h.isDay)),
                  "isDay" to JsonPrimitive(h.isDay),
                  "temperature" to JsonPrimitive(h.temperature),
                  "uvIndex" to JsonPrimitive(h.uvIndex),
                ),
              )
            },
          ),
        )
        put(
          "days",
          JsonArray(
            report.days.mapIndexed { i, d ->
              JsonObject(
                mapOf(
                  "day" to JsonPrimitive(i + 1),
                  "condition" to JsonPrimitive(condition(d.code, true)),
                  "temperatureHigh" to JsonPrimitive(d.high),
                  "temperatureLow" to JsonPrimitive(d.low),
                  "chanceOfPrecipitation" to JsonPrimitive(d.precipitation),
                  "uvIndex" to JsonPrimitive(d.uvIndex),
                ),
              )
            },
          ),
        )
      }

    private val client: HttpClient by lazy {
      HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()
    }

    /** GET [url]'s body. A generic user agent: nothing of the user goes with the request. */
    fun httpGet(url: String): String {
      val response =
        client.send(
          HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", "android-simulator-desk-clock")
            .GET()
            .build(),
          HttpResponse.BodyHandlers.ofString(),
        )
      // Open-Meteo answers its errors (a limit, a bad request) with JSON: let [parse] read it.
      if (response.statusCode() !in 200..299 && !response.body().trimStart().startsWith("{")) {
        throw OpenMeteo.Unavailable("HTTP ${response.statusCode()}")
      }
      return response.body()
    }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.double(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull
  }
}

private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())
