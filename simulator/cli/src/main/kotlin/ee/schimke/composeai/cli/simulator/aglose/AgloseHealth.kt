package ee.schimke.composeai.cli.simulator.aglose

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Wear Health Services (`whs`). The simulator sets an exercise's totals, apksim adds to them, so a
 * total goes in as what it lacks and cannot go down.
 */
internal class AgloseHealth(private val app: () -> AgloseApp) {

  fun handle(request: JsonObject): JsonObject {
    val op = request.string("op") ?: "status"
    val fields =
      OPS[op]
        ?: throw IllegalArgumentException(
          "whs: the aglose backend's `op` is ${OPS.keys.joinToString()}, not $op",
        )
    val unsupported = request.keys - setOf("cmd", "id", "device", "op") - fields
    require(unsupported.isEmpty()) {
      "whs: the aglose backend's $op does not take ${unsupported.sorted().joinToString()}"
    }
    when (op) {
      "status" -> {}
      "metrics" -> readings(request).forEach(::act)
      "exerciseUpdate" -> exerciseUpdate(request)
      "availability" -> act(availability(request))
      "autoPause" -> act("whs auto-pause")
      "autoResume" -> act("whs auto-resume")
      "endExercise" -> act("whs end ${word(request, "reason", END_REASONS)}")
      "otherAppExercise" -> {
        val active = request["active"]?.jsonPrimitive?.booleanOrNull ?: true
        val type = request.string("exerciseType") ?: "RUNNING"
        act("whs other-app ${if (active) exerciseWord(type) else "off"}")
      }
      "healthEvent" -> act("whs ${word(request, "type", HEALTH_EVENTS, "FALL_DETECTED")}")
      "userActivity" -> act("whs ${word(request, "state", USER_ACTIVITIES, "PASSIVE")}")
      "capabilities" -> capabilities(request)
      "reset" -> RESET.forEach { act("whs $it") }
    }
    return state(act("whs"))
  }

  /** What has a value at any time, as apksim's commands. */
  private fun readings(request: JsonObject): List<String> {
    val latitude = request.number("latitude")
    val longitude = request.number("longitude")
    require((latitude == null) == (longitude == null)) {
      "whs: the aglose backend takes `latitude` and `longitude` together"
    }
    val pace = request.number("paceMillisPerKm")
    require(pace == null || pace > 0) { "whs: `paceMillisPerKm` is above 0, not $pace" }
    // apksim has one of the two, and works the other out.
    val speed = request.number("speedMps") ?: pace?.let { 1_000_000 / it }
    return listOfNotNull(
      request.number("heartRate")?.let { "sensor heart-rate ${plain(it)}" },
      if (latitude == null) null else "location ${plain(latitude)} ${plain(longitude!!)}",
      speed?.let { "whs speed ${plain(it)}" },
      request.number("stepsPerMinute")?.let { "whs cadence ${plain(it)}" },
      request.number("absoluteElevationMeters")?.let { "whs elevation ${plain(it)}" },
      request.number("vo2Max")?.let { "whs vo2max ${plain(it)}" },
    )
  }

  private fun exerciseUpdate(request: JsonObject) {
    val readings = readings(request)
    val now = totals(act("whs").substringBefore(" | "))
    // Without an exercise there are no totals to set, and in the simulator the command does
    // nothing.
    val amounts =
      if (now.isEmpty()) emptyList()
      else
        TOTALS.mapNotNull { (field, total) ->
          val wanted = request.number(field) ?: return@mapNotNull null
          val has = now.getValue(total.name)
          // apksim answers to a tenth.
          require(wanted > has - 0.1) {
            "whs: the aglose backend cannot take $field down from ${plain(has)} to ${plain(wanted)}"
          }
          if (wanted - has < 0.05) null else total.command + plain(wanted - has)
        }
    // Amounts first: each reading tells the app of the exercise again, with the new totals.
    (amounts + readings).forEach(::act)
  }

  private fun availability(request: JsonObject): String {
    val type = request.string("dataType") ?: "HEART_RATE_BPM"
    return when (type.uppercase(Locale.ROOT)) {
      "HEART_RATE_BPM" ->
        "whs heart-rate ${word(request, "availability", HEART_RATE_AVAILABILITY, "AVAILABLE")}"
      "LOCATION" -> "whs gps ${word(request, "availability", GPS_AVAILABILITY, "AVAILABLE")}"
      else ->
        throw IllegalArgumentException(
          "whs: the aglose backend's `dataType` is HEART_RATE_BPM or LOCATION, not $type",
        )
    }
  }

  /** apksim is told what the watch lacks, all of it each time. */
  private fun capabilities(request: JsonObject) {
    val exercises = EXERCISES.values.toSet()
    var lacks = lacking(act("whs"))
    (request["exerciseTypes"] as? JsonArray)?.let { types ->
      val has = types.map { exerciseWord(it.jsonPrimitive.content) }.toSet()
      lacks = lacks - exercises + (exercises - has)
    }
    request["autoPause"]?.jsonPrimitive?.booleanOrNull?.let {
      lacks = if (it) lacks - "auto-pause" else lacks + "auto-pause"
    }
    act("whs lacks ${lacks.ifEmpty { setOf("nothing") }.joinToString(" ")}")
  }

  /**
   * "exercise active running active=12s steps=30 distance=20.0m calories=1.5kcal laps=0 floors=0.0
   * climbed=0.0m | today steps=30 distance=20.0m calories=1.5kcal floors=0.0 | lacks golf", with
   * more parts between.
   */
  private fun state(answer: String): JsonObject {
    val parts = answer.split(" | ")
    val exercise = parts.first()
    val now = totals(exercise)
    val words = exercise.split(' ')
    fun part(name: String) =
      parts.drop(1).firstOrNull { it.startsWith("$name ") }?.substringAfter(' ')
    return buildJsonObject {
      put(
        "exercise",
        buildJsonObject {
          put("state", STATES[words[1]] ?: "UNKNOWN")
          if (now.isNotEmpty()) {
            put("exerciseType", exerciseName(words[2]))
            put("activeDurationMs", (now.getValue("active") * 1000).toLong())
            put("lapCount", now.getValue("laps").toInt())
            put("elevationGainMeters", now.getValue("climbed"))
            putTotals(now)
          }
          val other = part("other-app")
          put("otherAppActive", other != null)
          if (other != null) put("otherAppExerciseType", exerciseName(other))
        },
      )
      part("today")?.let { put("today", buildJsonObject { putTotals(totals(it)) }) }
      put("heartRateAvailability", name(HEART_RATE_AVAILABILITY, part("heart-rate")))
      put("locationAvailability", name(GPS_AVAILABILITY, part("gps")))
      put("asleep", "asleep" in parts)
      put("lacks", JsonArray(lacking(answer).map(::JsonPrimitive)))
    }
  }

  private fun JsonObjectBuilder.putTotals(now: Map<String, Double>) {
    TOTALS.forEach { (field, total) ->
      val value = now.getValue(total.name)
      put(field, if (total.name == "steps") JsonPrimitive(value.toLong()) else JsonPrimitive(value))
    }
  }

  private fun totals(text: String): Map<String, Double> =
    AMOUNT.findAll(text).associate { it.groupValues[1] to it.groupValues[2].toDouble() }

  private fun lacking(answer: String): Set<String> =
    answer
      .split(" | ")
      .firstOrNull { it.startsWith("lacks ") }
      ?.removePrefix("lacks ")
      ?.split(' ')
      ?.toSet() ?: emptySet()

  private fun name(words: Map<String, String>, word: String?): String =
    words.entries.first { it.value == (word ?: "auto") }.key

  private fun word(
    request: JsonObject,
    field: String,
    words: Map<String, String>,
    default: String? = null,
  ): String {
    val asked = request.string(field) ?: default
    return words[asked?.trim()?.uppercase(Locale.ROOT)]
      ?: throw IllegalArgumentException(
        "whs: the aglose backend's `$field` is ${words.keys.joinToString(" or ")}, not $asked",
      )
  }

  private fun exerciseWord(name: String): String =
    when (val asked = name.trim().uppercase(Locale.ROOT)) {
      "TREADMILL" -> "treadmill"
      "HIIT" -> "hiit"
      else -> EXERCISES[asked]
    }
      ?: throw IllegalArgumentException(
        "whs: no exercise type $name (${EXERCISES.keys.joinToString()})",
      )

  private fun exerciseName(word: String): String =
    EXERCISES.entries.firstOrNull { it.value == word }?.key ?: word

  /** Never with an exponent, which `toString` gives small and large numbers. */
  private fun plain(value: Double): String =
    BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

  private fun act(line: String): String = app().command(line)

  /** A total by apksim's name in its answer, and the command that adds to it. */
  private class Total(val name: String, val command: String)

  companion object {
    private val READINGS =
      setOf("heartRate", "latitude", "longitude", "speedMps", "paceMillisPerKm") +
        setOf("stepsPerMinute", "absoluteElevationMeters", "vo2Max")

    private val TOTALS =
      mapOf(
        "steps" to Total("steps", "sensor steps +"),
        "distanceMeters" to Total("distance", "whs distance "),
        "calories" to Total("calories", "whs calories "),
        "floors" to Total("floors", "whs floors "),
      )

    private val OPS: Map<String, Set<String>> =
      mapOf(
        "status" to emptySet(),
        "exerciseUpdate" to READINGS + TOTALS.keys,
        "metrics" to READINGS - "heartRate",
        "availability" to setOf("dataType", "availability"),
        "autoPause" to emptySet(),
        "autoResume" to emptySet(),
        "endExercise" to setOf("reason"),
        "otherAppExercise" to setOf("active", "exerciseType"),
        "healthEvent" to setOf("type"),
        "userActivity" to setOf("state"),
        "capabilities" to setOf("exerciseTypes", "autoPause"),
        "reset" to emptySet(),
      )

    /** The command here, and the fields of all its operations. */
    val FIELDS: Map<String, Set<String>> = mapOf("whs" to OPS.values.flatten().toSet() + "op")

    /** The exercise itself is the app's, and goes on. */
    private val RESET =
      listOf("heart-rate auto", "gps auto", "speed off", "cadence off", "elevation off") +
        listOf("vo2max off", "awake", "other-app off", "lacks nothing")

    private val STATES =
      mapOf(
        "preparing" to "PREPARING",
        "active" to "ACTIVE",
        "paused" to "USER_PAUSED",
        "auto-paused" to "AUTO_PAUSED",
        "ended" to "ENDED",
      )
    private val HEART_RATE_AVAILABILITY =
      mapOf(
        "AVAILABLE" to "auto",
        "UNAVAILABLE" to "unavailable",
        "UNAVAILABLE_DEVICE_OFF_BODY" to "off-body",
      )
    private val GPS_AVAILABILITY =
      mapOf(
        "AVAILABLE" to "auto",
        "UNAVAILABLE" to "unavailable",
        "NO_GNSS" to "no-gnss",
        "ACQUIRING" to "acquiring",
        "ACQUIRED_TETHERED" to "tethered",
      )
    private val END_REASONS =
      mapOf(
        "AUTO_END_PERMISSION_LOST" to "permission-lost",
        "AUTO_END_PAUSE_EXPIRED" to "pause-expired",
        "AUTO_END_MISSING_LISTENER" to "missing-listener",
        "AUTO_END_PREPARE_EXPIRED" to "prepare-expired",
      )
    private val HEALTH_EVENTS = mapOf("FALL_DETECTED" to "fall")
    private val USER_ACTIVITIES = mapOf("PASSIVE" to "awake", "ASLEEP" to "asleep")
    private val EXERCISES =
      mapOf(
        "RUNNING" to "running",
        "WALKING" to "walking",
        "BIKING" to "biking",
        "BIKING_STATIONARY" to "stationary-biking",
        "RUNNING_TREADMILL" to "treadmill",
        "HIKING" to "hiking",
        "SWIMMING_POOL" to "pool-swimming",
        "SWIMMING_OPEN_WATER" to "open-water-swimming",
        "WORKOUT" to "workout",
        "YOGA" to "yoga",
        "STRENGTH_TRAINING" to "strength-training",
        "ELLIPTICAL" to "elliptical",
        "ROWING" to "rowing",
        "ROWING_MACHINE" to "rowing-machine",
        "STAIR_CLIMBING" to "stair-climbing",
        "GOLF" to "golf",
        "SKIING" to "skiing",
        "SNOWBOARDING" to "snowboarding",
        "HIGH_INTENSITY_INTERVAL_TRAINING" to "hiit",
        "PILATES" to "pilates",
        "CALISTHENICS" to "calisthenics",
        "STRETCHING" to "stretching",
      )
    private val AMOUNT = Regex("""(\w+)=(-?\d+(?:\.\d+)?)""")
  }
}
