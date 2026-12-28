package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The control protocol's device and system commands over aglose's apksim: where the device is, its
 * network and sensors, its settings, and what the app posted or scheduled.
 *
 * Replies keep the simulator's field names, but hold only what apksim says, so most have fewer
 * fields. What apksim cannot do is refused rather than half done.
 */
internal class AgloseDevice(private val watch: AgloseWatch, private val app: () -> AgloseApp) {

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "location" -> location(request)
      "network" -> network(request)
      "health" -> health(request)
      "weather" -> weather(request)
      "accel" -> accel(request)
      "battery" -> battery(request)
      "rotary" -> rotary(request)
      "bluetooth" -> bluetooth(request)
      "display" -> {
        request.string("cutout")?.let(::setCutout)
        display()
      }
      "device" -> device(request)
      "fold" -> fold(request)
      "fontScale" -> {
        act("fontscale ${request.required("value")}")
        display()
      }
      "qualifiers" -> qualifiers(request)
      "uimode" -> {
        val night = request.required("night")
        require(night in NIGHT) { "uimode: `night` is ${NIGHT.keys.joinToString()}, not $night" }
        act("appearance ${NIGHT.getValue(night)}")
        display()
      }
      "timezone" -> {
        act("timezone ${request.required("value")}")
        buildJsonObject { put("timezone", act("timezone")) }
      }
      "clipboard" -> clipboard(request)
      "permissions" -> permissions(request)
      "biometric" -> biometric(request)
      "notifications" -> notifications(request)
      "notification" -> notification(request)
      "activities" -> activities()
      "recreate" -> {
        act("recreate")
        activities().getValue("activities").jsonArray.firstOrNull()?.jsonObject
          ?: JsonObject(emptyMap())
      }
      "services" -> services()
      "jobs" -> jobs(request)
      "alarms" -> alarms()
      else -> error("unreachable: $cmd")
    }

  private fun location(request: JsonObject): JsonObject {
    val lat = request.number("lat")
    val lng = request.number("lng")
    val route = request.string("route")
    val op = request.string("op")
    require(listOf(lat ?: lng, route, op).count { it != null } <= 1) {
      "location: `lat` and `lng`, `route` or `op`, not several"
    }
    when {
      route != null -> {
        require(request.boolean("loop") != false) { "location: apksim's routes always loop" }
        if (route in ROUTES) act("location $route")
        else {
          val file = File(route).absoluteFile
          require(file.isFile && file.extension.equals("gpx", ignoreCase = true)) {
            "location: `route` is ${ROUTES.joinToString()} or a .gpx file, not $route"
          }
          act("location gpx $file")
        }
      }
      lat != null || lng != null -> {
        require(lat != null && lng != null) { "location: `lat` and `lng` go together" }
        act("location $lat $lng")
      }
      op == "stop" -> {
        // `location none` would take the fix away; the simulator's stop stays where the route was.
        fix()?.let { (lat, lng) -> act("location $lat $lng") }
      }
      else -> require(op == null || op == "get") { "location: `op` is get or stop, not $op" }
    }
    val (atLat, atLng) = fix() ?: (null to null)
    return buildJsonObject {
      put("lat", atLat)
      put("lng", atLng)
      if (route != null) {
        put("name", route)
        put("state", "playing")
        put("loop", true)
      }
    }
  }

  /** `48.850000, 2.350000` at the start of the answer, or `none`. */
  private fun fix(): Pair<Double, Double>? =
    FIX.find(act("location"))?.destructured?.let { (lat, lng) -> lat.toDouble() to lng.toDouble() }

  private fun network(request: JsonObject): JsonObject {
    val mode = request.string("mode")
    val latency = request.int("latencyMs")
    val kbps = request.int("kbps")
    require(mode == null || mode in MODES) {
      "network: the aglose backend's modes are ${MODES.joinToString()}, not $mode"
    }
    require(mode != "offline" || (latency == null && kbps == null)) {
      "network: an offline network has no latency or speed"
    }
    if (mode == "offline") act("network offline")
    else if (mode != null) {
      if (OFFLINE.containsMatchIn(networkProfile())) act("network online")
      act("network wifi ${onOff(mode == "wifi")}")
      act("network cellular ${onOff(mode == "cellular")}")
    }
    request.boolean("wifi")?.let { act("network wifi ${onOff(it)}") }
    request.boolean("data")?.let { act("network cellular ${onOff(it)}") }
    if (latency != null || kbps != null) {
      act(
        "network" +
          latency?.let { " latency $it" }.orEmpty() +
          kbps?.let { " bandwidth $it" }.orEmpty(),
      )
    }
    return networkState()
  }

  private fun networkProfile() = act("network").substringBefore(';')

  private fun networkState(): JsonObject {
    // "network: live, offline; ...; wifi on, not connected (offline), ...; mobile data off"
    val answer = act("network")
    val offline = OFFLINE.containsMatchIn(answer.substringBefore(';'))
    val wifi = "wifi on" in answer
    val data = "mobile data on" in answer
    val default =
      when {
        offline -> null
        wifi -> "wifi"
        data -> "cellular"
        else -> null
      }
    return buildJsonObject {
      put("mode", if (offline) "offline" else default)
      put("wifi", wifi)
      put("data", data)
      put("connected", default != null)
      put("default", default)
      put("metered", default == "cellular")
      put("answer", answer)
    }
  }

  private fun health(request: JsonObject): JsonObject {
    request.int("heartRate")?.let { act("sensor heart-rate $it") }
    request.int("steps")?.let { act("sensor steps $it") }
    // "watch worn, heart-rate 72, steps 1200 of 8000, interactive"
    val goal =
      request.int("stepGoal")?.let {
        val answer = act("watch step-goal $it")
        checkNotNull(STEP_GOAL.find(answer)) { "apksim: $answer" }.groupValues[1].toInt()
      }
    val sensors = act("sensor").split("; ")
    // "heart_rate: 80.00  [Goldfish Heart rate sensor, type 21, ...]"
    fun reading(type: Int) =
      sensors
        .firstOrNull { ", type $type," in it }
        ?.substringAfter(": ")
        ?.substringBefore("  [")
        ?.toDoubleOrNull()
        ?.toInt()
    return buildJsonObject {
      put("heartRate", reading(HEART_RATE))
      put("steps", reading(STEP_COUNTER))
      if (goal != null) put("stepGoal", goal)
    }
  }

  /**
   * The weather a watch gives its watch faces. apksim takes degrees Celsius and answers in the
   * watch's unit; its high and low are those of day 0. Its hours and days cannot be taken away one
   * by one, so the ones given here join those set before.
   */
  private fun weather(request: JsonObject): JsonObject {
    val unit = request["temperatureUnit"]?.let { fahrenheit(it as? JsonPrimitive) }
    val hours = request.forecasts("hours", HOUR_FIELDS)
    val days = request.forecasts("days", DAY_FIELDS)
    val inFahrenheit = unit ?: (weatherState().string("temperatureUnit") == "F")
    fun celsius(degrees: Double) = if (inFahrenheit) (degrees - 32) / 1.8 else degrees

    fun JsonObject.degrees(field: String, word: String) =
      number(field)?.let { listOf(word, String.format(Locale.ROOT, "%.2f", celsius(it))) }.orEmpty()
    fun JsonObject.highLow() = degrees("temperatureHigh", "high") + degrees("temperatureLow", "low")
    fun JsonObject.condition(field: String) =
      this[field]?.let { listOf(weatherCondition(it as? JsonPrimitive)) }.orEmpty()
    fun JsonObject.rest() =
      int("chanceOfPrecipitation")?.let { listOf("precip", "$it") }.orEmpty() +
        int("uvIndex")?.let { listOf("uv", "$it") }.orEmpty()

    // Every line is made, and so checked, before the first one is sent.
    val now =
      request.condition("condition") + request.degrees("temperature", "temp") + request.rest()
    val today = request.highLow()
    val lines = mutableListOf<List<String>>()
    if (now.isNotEmpty()) lines += now
    if (today.isNotEmpty()) lines += listOf("day", "0") + today
    hours.forEachIndexed { index, hour ->
      lines +=
        listOf("hour", "${hour.int("hour") ?: (index + 1)}") +
          hour.condition("condition") +
          hour.degrees("temperature", "temp") +
          hour.rest()
    }
    days.forEachIndexed { index, day ->
      val night = day.condition("conditionNight")
      lines +=
        listOf("day", "${day.int("day") ?: (index + 1)}") +
          day.condition(if ("conditionDay" in day) "conditionDay" else "condition") +
          (if (night.isEmpty()) night else listOf("night") + night) +
          day.highLow() +
          day.rest()
    }
    if (unit != null) lines.add(0, listOf("unit", if (unit) "f" else "c"))
    // Last, because setting any weather turns it on.
    request.boolean("available")?.let { lines += listOf(onOff(it)) }
    lines.forEach { act("watch weather ${it.joinToString(" ")}") }
    return weatherState()
  }

  private fun weatherState(): JsonObject {
    // "weather on now clear precip 10 uv 3 temp 21C; day 0 clear precip 10 uv 3 night clear ..."
    val answer = act("watch weather")
    val (on, condition, precipitation, uv, temperature, unit) =
      checkNotNull(WEATHER.find(answer)) { "apksim: $answer" }.destructured
    val (high, low) = checkNotNull(TODAY.find(answer)) { "apksim: $answer" }.destructured
    return buildJsonObject {
      put("available", on == "on")
      put("condition", CONDITIONS.indexOf(condition))
      put("temperature", temperature.toInt())
      put("temperatureHigh", high.toInt())
      put("temperatureLow", low.toInt())
      put("temperatureUnit", unit)
      put("chanceOfPrecipitation", precipitation.toInt())
      put("uvIndex", uv.toInt())
    }
  }

  private fun fahrenheit(unit: JsonPrimitive?): Boolean =
    when (unit?.contentOrNull?.uppercase()) {
      "F",
      "FAHRENHEIT" -> true
      "C",
      "CELSIUS" -> false
      else -> throw IllegalArgumentException("weather: `temperatureUnit` is C or F, not $unit")
    }

  /** By name, or by its number in the Watch Face Format. */
  private fun weatherCondition(condition: JsonPrimitive?): String {
    val name = condition?.contentOrNull.orEmpty().lowercase().replace('_', '-').replace(' ', '-')
    return CONDITIONS.getOrNull(name.toIntOrNull() ?: CONDITIONS.indexOf(name))
      ?: throw IllegalArgumentException(
        "weather: a condition is one of ${CONDITIONS.joinToString()}, not $condition",
      )
  }

  private fun JsonObject.forecasts(key: String, fields: Set<String>): List<JsonObject> {
    val list = (this[key] ?: return emptyList()) as? JsonArray
    return requireNotNull(list) { "weather: `$key` is an array" }
      .map { it.jsonObject }
      .onEach {
        val unsupported = it.keys - fields
        require(unsupported.isEmpty()) {
          "weather: the aglose backend's `$key` do not take ${unsupported.sorted().joinToString()}"
        }
        require((it.keys - setOf("hour", "day")).isNotEmpty()) {
          "weather: an empty entry in `$key`"
        }
      }
  }

  private fun accel(request: JsonObject): JsonObject {
    val (x, y, z) =
      listOf("x", "y", "z").map { axis ->
        request.number(axis)
          ?: throw IllegalArgumentException("accel: apksim needs `x`, `y` and `z` together")
      }
    act("sensor accel $x $y $z")
    return buildJsonObject {
      put("x", x)
      put("y", y)
      put("z", z)
    }
  }

  private fun battery(request: JsonObject): JsonObject {
    val plugged =
      request.string("plugged") ?: request.boolean("charging")?.let { if (it) "ac" else "none" }
    require(plugged == null || plugged == "none" || plugged in PLUGS) {
      "battery: `plugged` is ${PLUGS.joinToString()} or none, not $plugged"
    }
    val words =
      listOfNotNull(
        request.int("level")?.toString(),
        if (plugged == "none") "unplugged" else plugged,
        request.boolean("powerSave")?.let { "saver ${onOff(it)}" },
      )
    // "battery: 9%, unplugged, saver off"
    val answer = act((listOf("battery") + words).joinToString(" "))
    val (level, power, saver) =
      checkNotNull(BATTERY.matchEntire(answer)) { "apksim: $answer" }.destructured
    return buildJsonObject {
      put("level", level.toInt())
      put("plugged", if (power == "unplugged") "none" else power)
      put("charging", power != "unplugged")
      put("powerSave", saver == "on")
    }
  }

  private fun rotary(request: JsonObject): JsonObject {
    val delta = request.number("delta") ?: -1.0
    val count = request.int("count") ?: 1
    // apksim's positive turns scroll down, the simulator's negative ones do.
    act("rotary ${-delta} $count ${request.int("intervalMs") ?: ROTARY_MS}")
    return buildJsonObject {
      put("delta", delta)
      put("count", count)
    }
  }

  private fun bluetooth(request: JsonObject): JsonObject {
    when (val op = request.string("op") ?: "status") {
      "status" -> {}
      "enable" -> act("bluetooth on")
      "disable" -> act("bluetooth off")
      else ->
        throw IllegalArgumentException(
          "bluetooth: the aglose backend's `op` is status, enable or disable, not $op",
        )
    }
    // "on (STATE_ON, name ..., address ...)", or "none (no android.hardware.bluetooth)"
    val state = act("bluetooth").substringBefore(' ')
    return buildJsonObject {
      put("present", state != "none")
      put("enabled", state == "on")
      if (state != "none") put("state", state)
    }
  }

  /**
   * The cutout a `display` command set, by apksim's name, for the app's next start to have it too.
   */
  var cutout: String? = null
    private set

  private fun setCutout(name: String) {
    require(name in CUTOUTS) { "display: `cutout` is ${CUTOUTS.keys.joinToString()}, not $name" }
    val theirs = CUTOUTS.getValue(name)
    act("cutout $theirs")
    cutout = theirs
  }

  /** `tall [Rect(315, 0 - 507, 96)] safe=Rect(0, 96 - 0, 0)`, or `none`. */
  private fun cutoutNow(): JsonObject {
    val answer = act("cutout")
    val name = answer.substringBefore(' ')
    val rects = RECT.findAll(answer).map { it.groupValues.drop(1).map(String::toInt) }.toList()
    return buildJsonObject {
      put("name", CUTOUTS.entries.firstOrNull { it.value == name }?.key ?: name)
      if (rects.isEmpty()) return@buildJsonObject
      fun sides(of: List<Int>) = buildJsonObject {
        listOf("left", "top", "right", "bottom").zip(of).forEach { (side, px) -> put(side, px) }
      }
      put("boundingRects", JsonArray(rects.dropLast(1).map(::sides)))
      put("safeInsets", sides(rects.last()))
    }
  }

  private fun display(): JsonObject {
    val info = app().info()
    return buildJsonObject {
      put("widthDp", (info.width / info.density).roundToInt())
      put("heightDp", (info.height / info.density).roundToInt())
      put("width", info.width)
      put("height", info.height)
      put("density", info.density)
      put("orientation", if (info.width > info.height) "landscape" else "portrait")
      put("rotation", info.rotation)
      try {
        put("cutout", cutoutNow())
      } catch (_: AgloseCommandFailed) {
        // An older build has no cutouts.
      }
      put("fontScale", info.fontScale)
      put("night", info.night)
      put("locale", info.locale)
    }
  }

  private fun device(request: JsonObject): JsonObject {
    val value = request.required("value")
    val name = DEVICES[value]
    require(name != null) { "device: ${DEVICES.keys.joinToString()}, not $value" }
    act("device $name")
    if (name == FOLDABLE) act("fold ${if (value == "foldable") "open" else "closed"}")
    return JsonObject(mapOf<String, JsonElement>("preset" to JsonPrimitive(value)) + display())
  }

  private fun fold(request: JsonObject): JsonObject {
    val value = request.string("value")
    val angle = request.number("angle")
    require(value == null || angle == null) { "fold: `value` or `angle`, not both" }
    if (value != null) {
      val state = FOLDS[value]
      require(state != null) { "fold: ${FOLDS.keys.joinToString()}, not $value" }
      act("fold $state")
    } else if (angle != null) {
      require(angle in 0.0..180.0) { "fold: `angle` is from 0 to 180" }
      act("fold angle $angle")
    }
    return buildJsonObject { put("answer", act("fold")) }
  }

  /** Night mode, direction and language; anything else would need a display of another shape. */
  private fun qualifiers(request: JsonObject): JsonObject {
    val value = request.required("value")
    require(value.startsWith("+")) { "qualifiers: the aglose backend only adds (`+night`)" }
    // A language's region is a part of its own: `en-rGB`.
    val lines =
      value.drop(1).split(Regex("-(?!r[A-Z]{2}\\b)")).map { part ->
        QUALIFIERS[part]
          ?: part.takeIf(LOCALE::matches)?.let { "locale ${it.replace("-r", "-")}" }
          ?: throw IllegalArgumentException(
            "qualifiers: the aglose backend takes a language, ${QUALIFIERS.keys.joinToString()}, not $part",
          )
      }
    lines.forEach(::act)
    return display()
  }

  private fun clipboard(request: JsonObject): JsonObject {
    request.string("text")?.let { text ->
      require('\n' !in text && text.isNotEmpty()) { "clipboard: apksim takes one line of text" }
      act("clipboard set $text")
    }
    val text = act("clipboard")
    return buildJsonObject {
      put(
        "items",
        JsonArray(
          if (text == "(empty)") emptyList() else listOf(buildJsonObject { put("text", text) }),
        ),
      )
    }
  }

  private fun permissions(request: JsonObject): JsonObject {
    if (request.boolean("reset") == true) act("permission reset")
    val policy = request.string("policy") ?: "grant".takeIf { request.boolean("reset") == true }
    if (policy != null) {
      require(policy in POLICIES) {
        "permissions: `policy` is ${POLICIES.joinToString()}, not $policy"
      }
      act("permission policy $policy")
    }
    request.strings("grant").forEach { act("permission grant $it") }
    request.strings("deny").forEach { act("permission revoke $it") }
    when (val answer = request.string("answer")) {
      null -> {}
      "grant" -> act("permission allow")
      "deny" -> act("permission deny")
      else -> throw IllegalArgumentException("permissions: `answer` is grant or deny, not $answer")
    }
    // "waiting: none; granted: CAMERA, health.READ_STEPS"
    val state = act("permission")
    fun names(label: String) =
      state
        .substringAfter("$label: ")
        .substringBefore(';')
        .split(", ")
        .filter { it.isNotEmpty() && it != "none" }
        .map { if ('.' in it && !it.startsWith("health.")) it else "android.permission.$it" }
    return buildJsonObject {
      put(
        "pending",
        JsonArray(
          listOfNotNull(
            names("waiting")
              .takeIf { it.isNotEmpty() }
              ?.let { asked ->
                buildJsonObject { put("ask", JsonArray(asked.map(::JsonPrimitive))) }
              },
          ),
        ),
      )
      put(
        "state",
        JsonObject(names("granted").associateWith { JsonPrimitive("granted") }),
      )
    }
  }

  private fun biometric(request: JsonObject): JsonObject {
    request.boolean("enrolled")?.let { act("biometrics ${if (it) "enroll" else "unenroll"}") }
    request.string("answer")?.let { answer ->
      val word = BIOMETRIC_ANSWERS[answer]
      require(word != null) {
        "biometric: the aglose backend answers ${BIOMETRIC_ANSWERS.keys.joinToString()}, not $answer"
      }
      act("biometrics $word")
    }
    return buildJsonObject { put("answer", act("biometrics")) }
  }

  private fun notifications(request: JsonObject): JsonObject {
    when (val op = request.string("op")) {
      null -> {}
      "open" -> return watch.show("notifications")
      "close" -> return watch.show("face")
      "clear" -> act("notifications clear")
      else -> throw IllegalArgumentException("notifications: `op` is open, close or clear, not $op")
    }
    val json = String(Base64.getDecoder().decode(act("notifications shell")))
    val posted = Json.parseToJsonElement(json).jsonArray.map { it.jsonObject }
    return buildJsonObject {
      // The icon is a picture, which the simulator's own list has not.
      put("notifications", JsonArray(posted.map { JsonObject(it - "icon") }))
    }
  }

  private fun notification(request: JsonObject): JsonObject {
    val asked = request.required("key")
    // A key holds the notification's tag, and a command's words end at a space.
    val key =
      if (asked.none(Char::isWhitespace)) asked
      else "b64:" + Base64.getEncoder().encodeToString(asked.toByteArray())
    when (val op = request.string("op") ?: "tap") {
      "tap" -> act("notifications open $key")
      // apksim counts a notification's buttons from 1.
      "action" -> act("notifications action $key ${(request.int("index") ?: 0) + 1}")
      "reply" -> reply(key, request)
      "dismiss" -> act("notifications dismiss $key")
      else ->
        throw IllegalArgumentException(
          "notification: the aglose backend's `op` is tap, action, reply or dismiss, not $op",
        )
    }
    return buildJsonObject {
      put("key", asked)
      request.string("text")?.let { put("reply", it) }
    }
  }

  /** apksim answers with the first button that takes a text; an `index` must be that one's. */
  private fun reply(key: String, request: JsonObject) {
    val text = request.required("text")
    require(text.isNotBlank() && '\n' !in text) { "notification: apksim takes one line of text" }
    request.int("index")?.let { index ->
      // "1: Reply (takes a text: Yes, No) ; 2: Mark read"
      val first =
        act("notifications actions $key").split(BUTTON).indexOfFirst { " (takes a " in it }
      require(index == first) { "notification: apksim replies by action $first, not $index" }
    }
    act("notifications reply $key $text")
  }

  /** "app.Detail=resumed; app.Main=stopped", the one on top first. */
  private fun activities(): JsonObject = buildJsonObject {
    watch.surface()?.let { put("surface", it) }
    put(
      "activities",
      JsonArray(
        entries(act("stack"), "; ").map {
          buildJsonObject {
            put("state", it.substringAfterLast('='))
            put("activity", it.substringBeforeLast('='))
          }
        },
      ),
    )
  }

  private fun services(): JsonObject = buildJsonObject {
    put(
      "services",
      JsonArray(
        entries(act("services"), ", ").map { buildJsonObject { put("service", it) } },
      ),
    )
  }

  private fun jobs(request: JsonObject): JsonObject {
    request.int("run")?.let { id -> act("jobs run $id") }
    return buildJsonObject {
      put(
        "jobs",
        JsonArray(
          entries(act("jobs"), " ; ")
            .mapNotNull { JOB.matchEntire(it) }
            .map { job ->
              val (id, service, seconds, waits) = job.destructured
              buildJsonObject {
                put("jobId", id.toInt())
                put("service", service)
                put("periodic", seconds.isNotEmpty())
                if (seconds.isNotEmpty()) put("intervalMs", seconds.toLong() * MS)
                put("waitingFor", waits.ifEmpty { null })
              }
            },
        ),
      )
    }
  }

  private fun alarms(): JsonObject = buildJsonObject {
    put(
      "alarms",
      JsonArray(
        entries(act("alarms"), " ; ")
          .mapNotNull { ALARM.matchEntire(it) }
          .mapIndexed { index, alarm ->
            val (type, at, every) = alarm.destructured
            buildJsonObject {
              put("index", index)
              put("type", ALARM_TYPES.getOrNull(type.toInt()) ?: type)
              put("triggerAtMs", at.toLong())
              put("intervalMs", every.toLongOrNull()?.let(::JsonPrimitive) ?: JsonNull)
            }
          },
      ),
    )
  }

  private fun entries(answer: String, separator: String) =
    if (answer == "none") emptyList() else answer.split(separator)

  private fun act(line: String): String = app().command(line)

  private fun onOff(on: Boolean) = if (on) "on" else "off"

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "location" to setOf("lat", "lng", "route", "loop", "op"),
        "network" to setOf("mode", "wifi", "data", "latencyMs", "kbps"),
        "health" to setOf("heartRate", "steps", "stepGoal"),
        "weather" to
          setOf(
            "available",
            "condition",
            "temperature",
            "temperatureHigh",
            "temperatureLow",
            "temperatureUnit",
            "chanceOfPrecipitation",
            "uvIndex",
            "hours",
            "days",
          ),
        "accel" to setOf("x", "y", "z"),
        "battery" to setOf("level", "plugged", "charging", "powerSave"),
        "rotary" to setOf("delta", "count", "intervalMs"),
        "bluetooth" to setOf("op"),
        "display" to setOf("cutout"),
        "device" to setOf("value"),
        "fold" to setOf("value", "angle"),
        "fontScale" to setOf("value"),
        "qualifiers" to setOf("value"),
        "uimode" to setOf("night"),
        "timezone" to setOf("value"),
        "clipboard" to setOf("text"),
        "permissions" to setOf("policy", "grant", "deny", "answer", "reset"),
        "biometric" to setOf("answer", "enrolled"),
        "notifications" to setOf("op"),
        "notification" to setOf("key", "op", "index", "text"),
        "activities" to emptySet(),
        "recreate" to emptySet(),
        "services" to emptySet(),
        "jobs" to setOf("run"),
        "alarms" to emptySet(),
      )

    /** `uimode`'s values; `auto` is day in the simulator too. */
    private val NIGHT = mapOf("yes" to "dark", "no" to "light", "auto" to "light")

    /** The names of the simulator's cutouts, and of apksim's. */
    val CUTOUTS: Map<String, String> =
      mapOf(
        "none" to "none",
        "punch-hole" to "hole",
        "tall" to "tall",
        "double" to "double",
        "corner" to "corner",
        "waterfall" to "waterfall",
      )

    private val RECT = Regex("Rect\\((-?\\d+), (-?\\d+) - (-?\\d+), (-?\\d+)\\)")

    private val POLICIES = listOf("grant", "deny", "ask")

    private val QUALIFIERS =
      mapOf(
        "ldrtl" to "debug rtl on",
        "ldltr" to "debug rtl off",
        "night" to "appearance dark",
        "notnight" to "appearance light",
      )

    private const val MS = 1000
    private const val ROTARY_MS = 20
    private const val HEART_RATE = 21
    private const val STEP_COUNTER = 19

    /** Its plain `foldable` has no hinge. */
    private const val FOLDABLE = "pixel-10-pro-fold"
    private val STEP_GOAL = Regex("""steps \d+ of (\d+)""")

    /** The Watch Face Format's conditions, each at its number. */
    private val CONDITIONS =
      listOf(
        "unknown",
        "clear",
        "cloudy",
        "fog",
        "heavy-rain",
        "heavy-snow",
        "rain",
        "snow",
        "sunny",
        "thunderstorm",
        "sleet",
        "light-snow",
        "light-rain",
        "mist",
        "partly-cloudy",
        "windy",
      )
    private val WEATHER =
      Regex("""^weather (on|off) now (\S+) precip (\d+) uv (\d+) temp (-?\d+)([CF])""")
    private val TODAY = Regex("""; day 0 .*? high (-?\d+)[CF] low (-?\d+)[CF]""")
    private val HOUR_FIELDS =
      setOf("hour", "condition", "temperature", "chanceOfPrecipitation", "uvIndex")
    private val DAY_FIELDS =
      setOf(
        "day",
        "condition",
        "conditionDay",
        "conditionNight",
        "temperatureHigh",
        "temperatureLow",
        "chanceOfPrecipitation",
        "uvIndex",
      )
    private val BUTTON = Regex(""" ; (?=\d+: )""")
    private val PLUGS = listOf("ac", "usb", "wireless")
    private val BATTERY = Regex("""battery: (\d+)%, (\w+).*, saver (on|off)""")
    private val ROUTES = listOf("run", "bike", "drive")
    private val MODES = listOf("wifi", "cellular", "offline")
    private val OFFLINE = Regex("""\boffline$""")
    private val FIX = Regex("""^(-?[\d.]+), (-?[\d.]+)""")
    private val LOCALE = Regex("""[a-z]{2,3}(-r[A-Z]{2})?(?=-|$)""")
    private val JOB =
      Regex("""(\d+): (\S+)(?: every (\d+) s)?(?: \(waits for (.+)\))?(?: running)?""")
    private val ALARM = Regex("""type (\d+) at (\d+)(?: every (\d+) ms)?""")
    private val ALARM_TYPES =
      listOf("RTC_WAKEUP", "RTC", "ELAPSED_REALTIME_WAKEUP", "ELAPSED_REALTIME")
    private val FOLDS = mapOf("open" to "open", "half" to "half", "close" to "closed")
    private val DEVICES =
      listOf("phone", "tablet", "desktop").associateWith { it } +
        listOf("foldable", "foldable-folded").associateWith { FOLDABLE }
    private val BIOMETRIC_ANSWERS =
      mapOf("succeed" to "match", "fail" to "nomatch", "cancel" to "cancel")
  }
}

internal fun JsonPrimitive.int(): Int = intOrNull ?: content.toDouble().toInt()

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.boolean(key: String): Boolean? =
  (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.number(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun JsonObject.int(key: String): Int? = number(key)?.toInt()

internal fun JsonObject.whole(key: String): Int =
  int(key) ?: throw IllegalArgumentException("`$key` (a number) is required")

internal fun JsonObject.required(key: String): String =
  string(key) ?: throw IllegalArgumentException("`$key` is required")

/** One string, or an array of them. */
internal fun JsonObject.strings(key: String): List<String> =
  when (val value = this[key]) {
    null -> emptyList()
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    else -> listOfNotNull((value as? JsonPrimitive)?.contentOrNull)
  }
