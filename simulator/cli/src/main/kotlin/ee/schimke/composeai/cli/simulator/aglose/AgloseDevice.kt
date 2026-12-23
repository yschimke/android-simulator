package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.Base64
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
internal class AgloseDevice(private val command: (String) -> String) {

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "location" -> location(request)
      "network" -> network(request)
      "health" -> health(request)
      "accel" -> accel(request)
      "rotary" -> rotary(request)
      "bluetooth" -> bluetooth(request)
      "display" -> display()
      "device" -> device(request)
      "fold" -> fold(request)
      "fontScale" -> {
        act("fontscale ${request.required("value")}")
        display()
      }
      "qualifiers" -> qualifiers(request)
      "timezone" -> {
        act("timezone ${request.required("value")}")
        buildJsonObject { put("timezone", command("timezone")) }
      }
      "clipboard" -> clipboard(request)
      "permissions" -> permissions(request)
      "biometric" -> biometric(request)
      "notifications" -> notifications()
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
        if (route in ROUTES) playRoute(route)
        else {
          val file = File(route).absoluteFile
          require(file.isFile && file.extension.equals("gpx", ignoreCase = true)) {
            "location: `route` is ${ROUTES.joinToString()} or a .gpx file, not $route"
          }
          playRoute("gpx $file")
        }
      }
      lat != null || lng != null -> {
        // apksim takes any number and says ok.
        require(lat != null && lat in -90.0..90.0) { "location: `lat` is from -90 to 90" }
        require(lng != null && lng in -180.0..180.0) { "location: `lng` is from -180 to 180" }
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

  /** apksim says why it plays no route in words of its own: `a route needs at least two points`. */
  private fun playRoute(route: String) {
    val answer = act("location $route")
    check(answer.startsWith("moving")) { "apksim: $answer" }
  }

  /** `48.850000, 2.350000` at the start of the answer, or `none`. */
  private fun fix(): Pair<Double, Double>? =
    FIX.find(command("location"))?.destructured?.let { (lat, lng) ->
      lat.toDouble() to lng.toDouble()
    }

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
    require(latency == null || kbps == null) {
      "network: apksim takes `latencyMs` or `kbps`, not both at once"
    }
    if (mode == "offline") act("network offline")
    else if (mode != null) {
      if (OFFLINE.containsMatchIn(networkProfile())) act("network online")
      act("network wifi ${onOff(mode == "wifi")}")
      act("network cellular ${onOff(mode == "cellular")}")
    }
    request.boolean("wifi")?.let { act("network wifi ${onOff(it)}") }
    request.boolean("data")?.let { act("network cellular ${onOff(it)}") }
    latency?.let { act("network latency $it") }
    kbps?.let { act("network bandwidth $it") }
    return networkState()
  }

  private fun networkProfile() = command("network").substringBefore(';')

  private fun networkState(): JsonObject {
    // "network: live, offline; ...; wifi on, not connected (offline), ...; mobile data off"
    val answer = command("network")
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
    request.int("heartRate")?.let {
      // apksim says ok on a device that has none.
      require(", type $HEART_RATE," in command("sensor")) {
        "health: this device has no heart-rate sensor"
      }
      act("sensor heart-rate $it")
    }
    request.int("steps")?.let { act("sensor steps $it") }
    val sensors = command("sensor").split("; ")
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
    val state = command("bluetooth").substringBefore(' ')
    return buildJsonObject {
      put("present", state != "none")
      put("enabled", state == "on")
      if (state != "none") put("state", state)
    }
  }

  private fun displaySize(): JsonObject {
    val display =
      Json.parseToJsonElement(command("ui tree")).jsonObject.getValue("display").jsonObject
    val width = display.int("width") ?: 0
    val height = display.int("height") ?: 0
    val density = display.number("density") ?: 1.0
    return buildJsonObject {
      put("widthDp", (width / density).roundToInt())
      put("heightDp", (height / density).roundToInt())
      put("width", width)
      put("height", height)
      put("density", density)
      put("orientation", if (width > height) "landscape" else "portrait")
    }
  }

  private fun display(): JsonObject =
    JsonObject(
      displaySize() +
        buildJsonObject {
          put("fontScale", command("fontscale").toDoubleOrNull())
          // "app {1.3 ?mcc0mnc [fr_FR] ldltr ... port night finger ...}": day is not said.
          put(
            "night",
            command("config").substringBefore("winConfig").split(' ').contains("night"),
          )
          put("locale", command("locale"))
        },
    )

  private fun device(request: JsonObject): JsonObject {
    val value = request.required("value")
    val name = DEVICES[value]
    require(name != null) { "device: ${DEVICES.keys.joinToString()}, not $value" }
    act("device $name")
    if (name == FOLDABLE) act("fold ${if (value == "foldable") "open" else "closed"}")
    // The size it reports is the last frame's; a screen that never rests is as new by then.
    command("settle $SETTLE_MS")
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
    return buildJsonObject { put("answer", command("fold")) }
  }

  /** Night mode and the language; anything else would need a display of another shape. */
  private fun qualifiers(request: JsonObject): JsonObject {
    val value = request.required("value")
    require(value.startsWith("+")) { "qualifiers: the aglose backend only adds (`+night`)" }
    val lines = buildList {
      var rest = value.drop(1)
      LOCALE.matchAt(rest, 0)?.let {
        add("locale ${it.value.replace("-r", "-")}")
        rest = rest.substring(it.range.last + 1).removePrefix("-")
      }
      if (rest.isNotEmpty()) {
        val appearance = mapOf("night" to "dark", "notnight" to "light")[rest]
        require(appearance != null) {
          "qualifiers: the aglose backend takes a language, night and notnight, not $rest"
        }
        add("appearance $appearance")
      }
    }
    lines.forEach(::act)
    return display()
  }

  private fun clipboard(request: JsonObject): JsonObject {
    request.string("text")?.let { text ->
      require('\n' !in text && text.isNotEmpty()) { "clipboard: apksim takes one line of text" }
      act("clipboard set $text")
    }
    val text = command("clipboard")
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
    request.strings("grant").forEach { act("permission grant $it") }
    request.strings("deny").forEach { act("permission revoke $it") }
    when (val answer = request.string("answer")) {
      null -> {}
      "grant" -> act("permission allow")
      "deny" -> act("permission deny")
      else -> throw IllegalArgumentException("permissions: `answer` is grant or deny, not $answer")
    }
    // "waiting: none; granted: CAMERA, health.READ_STEPS"
    val state = command("permission")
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
    return buildJsonObject { put("answer", command("biometrics")) }
  }

  private fun notifications(): JsonObject {
    val json = String(Base64.getDecoder().decode(command("notifications shell")))
    val posted = Json.parseToJsonElement(json).jsonArray.map { it.jsonObject }
    return buildJsonObject {
      // The icon is a picture, which the simulator's own list has not.
      put("notifications", JsonArray(posted.map { JsonObject(it - "icon") }))
    }
  }

  private fun notification(request: JsonObject): JsonObject {
    val key = request.required("key")
    when (val op = request.string("op") ?: "tap") {
      "tap" -> act("notifications open $key")
      // apksim counts a notification's buttons from 1.
      "action" -> act("notifications action $key ${(request.int("index") ?: 0) + 1}")
      "dismiss" -> act("notifications dismiss $key")
      else ->
        throw IllegalArgumentException(
          "notification: the aglose backend's `op` is tap, action or dismiss, not $op",
        )
    }
    return buildJsonObject { put("key", key) }
  }

  /** "app.Detail=resumed; app.Main=stopped", the one on top first. */
  private fun activities(): JsonObject = buildJsonObject {
    put(
      "activities",
      JsonArray(
        entries(command("stack"), "; ").map {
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
        entries(command("services"), ", ").map { buildJsonObject { put("service", it) } },
      ),
    )
  }

  private fun jobs(request: JsonObject): JsonObject {
    request.int("run")?.let { id ->
      val answer = act("jobs run $id")
      check(answer.startsWith("ran ")) { "apksim: $answer" }
    }
    return buildJsonObject {
      put(
        "jobs",
        JsonArray(
          entries(command("jobs"), " ; ")
            .mapNotNull { JOB.matchEntire(it) }
            .map { job ->
              val (id, service, seconds, waits) = job.destructured
              buildJsonObject {
                put("jobId", id.toInt())
                put("service", service)
                put("periodic", seconds.isNotEmpty())
                if (seconds.isNotEmpty()) put("intervalMs", seconds.toLong() * MS)
                put(
                  "waitingFor",
                  JsonArray(if (waits.isEmpty()) emptyList() else listOf(JsonPrimitive(waits))),
                )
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
        entries(command("alarms"), " ; ")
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

  private fun act(line: String): String {
    val answer = command(line)
    check(!AgloseBridge.failed(answer)) { "apksim: $answer" }
    return answer
  }

  private fun onOff(on: Boolean) = if (on) "on" else "off"

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "location" to setOf("lat", "lng", "route", "loop", "op"),
        "network" to setOf("mode", "wifi", "data", "latencyMs", "kbps"),
        "health" to setOf("heartRate", "steps"),
        "accel" to setOf("x", "y", "z"),
        "rotary" to setOf("delta", "count", "intervalMs"),
        "bluetooth" to setOf("op"),
        "display" to emptySet(),
        "device" to setOf("value"),
        "fold" to setOf("value", "angle"),
        "fontScale" to setOf("value"),
        "qualifiers" to setOf("value"),
        "timezone" to setOf("value"),
        "clipboard" to setOf("text"),
        "permissions" to setOf("grant", "deny", "answer", "reset"),
        "biometric" to setOf("answer", "enrolled"),
        "notifications" to emptySet(),
        "notification" to setOf("key", "op", "index"),
        "activities" to emptySet(),
        "recreate" to emptySet(),
        "services" to emptySet(),
        "jobs" to setOf("run"),
        "alarms" to emptySet(),
      )

    private const val MS = 1000
    private const val ROTARY_MS = 20
    private const val HEART_RATE = 21
    private const val STEP_COUNTER = 19
    private const val SETTLE_MS = 2_000

    /** Its plain `foldable` has no hinge. */
    private const val FOLDABLE = "pixel-10-pro-fold"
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

private fun JsonObject.required(key: String): String =
  string(key) ?: throw IllegalArgumentException("`$key` is required")

/** One string, or an array of them. */
private fun JsonObject.strings(key: String): List<String> =
  when (val value = this[key]) {
    null -> emptyList()
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    else -> listOfNotNull((value as? JsonPrimitive)?.contentOrNull)
  }
