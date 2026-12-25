package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `screenReader`: moves apksim's screen reader through the app, as the simulator's own does through
 * its. The order and the words are apksim's, so a transcript of one is not the other's.
 */
internal class AgloseScreenReader(
  private val event: (JsonObject) -> Unit,
  /** The screen's accessibility nodes in the control channel's shape, by their id in apksim. */
  private val nodes: () -> Map<String, JsonObject>,
  private val app: () -> AgloseApp,
) {
  private var enabled = false
  private val transcript = ArrayDeque<JsonObject>()
  private val unlabelled = LinkedHashMap<String, JsonObject>()
  private val unreachable = mutableListOf<JsonObject>()

  /** The last line of apksim's log that is in the transcript: it numbers them. */
  private var logged = 0

  /** One place it stops at: the node, what is said there, and what it is called. */
  private class Stop(
    val label: String,
    val says: String,
    val heading: Boolean,
    val json: JsonObject,
  ) {
    /** A switch has only what can be acted on to choose from. */
    val acts =
      (json["flags"] as? JsonArray).orEmpty().any { it.jsonPrimitive.content in ACTS } ||
        "customActions" in json
  }

  private class Stops(val all: List<Stop>, val focus: Int) {
    fun of(switch: Boolean): List<Int> = all.indices.filter { !switch || all[it].acts }
  }

  /** A start of the app has a screen reader that is off; one that was on is a device's setting. */
  fun started(started: AgloseApp) {
    logged = 0
    if (enabled) started.command(ON)
  }

  fun handle(request: JsonObject): JsonObject {
    val switch = request.boolean("switchAccess") == true
    val op =
      request.string("op")
        ?: when (request.boolean("enabled")) {
          null -> "status"
          true -> "enable"
          false -> "disable"
        }
    return when (op.lowercase()) {
      "enable",
      "on" -> status(switch) { enable() }
      "disable",
      "off" ->
        status(switch) {
          heard()
          app().command("screenreader off")
          enabled = false
        }
      "status" -> status(switch) {}
      "next" -> step(1, request, heading = false, switch)
      "previous",
      "prev" -> step(-1, request, heading = false, switch)
      "nextheading" -> step(1, request, heading = true, switch)
      "previousheading",
      "prevheading" -> step(-1, request, heading = true, switch)
      "to" -> to(request, switch)
      "activate",
      "click" -> act("activate", "activated")
      "longclick" -> act("longclick", "activated")
      "customaction" -> {
        val label = requireNotNull(request.string("label")) { "customAction: `label` is required" }
        JsonObject(act("action $label", "performed") + ("action" to JsonPrimitive(label)))
      }
      "scroll" -> scroll(request.string("direction") ?: "forward")
      "nodes",
      "list" -> nodes(switch)
      "scan" ->
        nodes(switch).let { all ->
          buildJsonObject {
            put("count", all.getValue("count"))
            put("unlabelled", all.getValue("unlabelled"))
            put("unlabelledCount", all.getValue("unlabelled").jsonArray.size)
          }
        }
      "transcript",
      "report" -> report()
      "cleartranscript",
      "clear" -> {
        heard()
        transcript.clear()
        unlabelled.clear()
        unreachable.clear()
        report()
      }
      else ->
        throw IllegalArgumentException(
          "screenReader has no op $op: enable, disable, status, next, previous, nextHeading, " +
            "previousHeading, to, activate, longClick, customAction, scroll, nodes, transcript, " +
            "report, clearTranscript, scan",
        )
    }
  }

  private fun enable() {
    if (enabled) return
    app().command(ON)
    enabled = true
  }

  /** The stops of the screen. apksim lists them only while its screen reader is on. */
  private fun stops(): Stops {
    enable()
    val answer =
      Json.parseToJsonElement(
          try {
            app().command("screenreader traversal json")
          } catch (e: AgloseCommandFailed) {
            if ("usage:" in e.message.orEmpty()) error(OLD)
            throw e
          },
        )
        // A build from before `json` ignores the word.
        .let { it as? JsonObject ?: error(OLD) }
    val shown = nodes()
    val all =
      answer.getValue("stops").jsonArray.map(JsonElement::jsonObject).map { stop ->
        val says = stop.string("says").orEmpty()
        val heading = stop.boolean("heading") == true
        val json = buildJsonObject {
          shown[stop.string("id")]?.forEach { (key, value) -> put(key, value) }
          put("bounds", stop.getValue("bounds"))
          put("announcement", says)
          if (stop.boolean("unlabeled") == true) put("unlabelled", true)
          if (heading) put("heading", true)
          stop["actions"]?.let { labels ->
            put(
              "customActions",
              JsonArray(labels.jsonArray.map { JsonObject(mapOf("label" to it)) }),
            )
          }
        }
        Stop(stop.string("label").orEmpty(), says, heading, json)
      }
    return Stops(all, answer.whole("focus"))
  }

  private fun status(switch: Boolean, change: () -> Unit): JsonObject {
    change()
    heard()
    return buildJsonObject {
      put("enabled", enabled)
      put("switchAccess", switch)
      if (enabled) {
        val stops = stops()
        val listed = stops.of(switch)
        put("count", listed.size)
        put("index", listed.indexOf(stops.focus))
        stops.all.getOrNull(stops.focus)?.let {
          put("focused", it.json)
          put("announcement", it.says)
        }
      }
      put("transcriptCount", transcript.size)
      put("unlabelledCount", unlabelled.size)
      put("unreachableCount", unreachable.size)
    }
  }

  private fun nodes(switch: Boolean): JsonObject {
    val stops = stops()
    val listed = stops.of(switch).map(stops.all::get)
    listed.forEach(::seen)
    val json = listed.mapIndexed { at, it -> JsonObject(it.json + ("index" to JsonPrimitive(at))) }
    return buildJsonObject {
      put("count", json.size)
      put("switchAccess", switch)
      put("nodes", JsonArray(json))
      put("unlabelled", JsonArray(json.filter { it.boolean("unlabelled") == true }))
    }
  }

  private fun step(by: Int, request: JsonObject, heading: Boolean, switch: Boolean): JsonObject {
    val stops = stops()
    val wanted = stops.of(switch).filter { !heading || stops.all[it].heading }
    check(wanted.isNotEmpty()) {
      "the screen reader found no ${if (heading) "heading" else "element"} to stop at"
    }
    var at = stops.focus
    var wrapped = false
    repeat((request.int("count") ?: 1).coerceAtLeast(1)) {
      val next =
        if (by > 0) wanted.firstOrNull { it > at } else wanted.lastOrNull { at < 0 || it < at }
      if (next == null) wrapped = true
      at = next ?: if (by > 0) wanted.first() else wanted.last()
      land(stops, at, if (heading) "heading" else if (by > 0) "next" else "previous")
    }
    return landed(stops, at, switch, "wrapped" to JsonPrimitive(wrapped))
  }

  /** Moves stop by stop, each announced, from where the focus is, over the end to the start. */
  private fun to(request: JsonObject, switch: Boolean): JsonObject {
    val stops = stops()
    val listed = stops.of(switch)
    listed.forEach { seen(stops.all[it]) }
    val label = request.string("label")
    val selector = request.filterKeys { it in SELECTORS }
    require(label != null || selector.isNotEmpty()) { "to: a `label` or a selector is required" }
    val found = listed.filter { matches(stops.all[it], label, selector) }
    if (found.isEmpty()) {
      val target = label?.let { "\"$it\"" } ?: JsonObject(selector).toString()
      val unnamed = listed.count { stops.all[it].json.boolean("unlabelled") == true }
      unreachable += buildJsonObject {
        put("target", target)
        put("mode", if (switch) "switch" else "screen-reader")
        put("reachableCount", listed.size)
        put("unlabelledCount", unnamed)
      }
      error(
        "$target is unreachable by ${if (switch) "switch-access" else "screen-reader"} traversal; " +
          "reachable: ${listed.map { stops.all[it].says }}",
      )
    }
    val target = found[Math.floorMod(request.int("index") ?: 0, found.size)]
    var steps = 0
    var at = stops.focus
    // Already there: said again, as the simulator does.
    if (at == target) land(stops, at, "to")
    while (at != target) {
      at = listed.firstOrNull { it > at } ?: listed.first()
      land(stops, at, "to")
      steps++
    }
    return landed(stops, target, switch, "steps" to JsonPrimitive(steps))
  }

  /** Puts apksim's focus on the stop [at] and notes what was said there. */
  private fun land(stops: Stops, at: Int, action: String) {
    // Straight there, since what is passed over was announced on the way, or is not to be.
    app().command("screenreader focus $at")
    heard()
    val stop = stops.all[at]
    seen(stop)
    said(stop.says, action, stop.json)
  }

  private fun landed(
    stops: Stops,
    at: Int,
    switch: Boolean,
    more: Pair<String, JsonElement>,
  ): JsonObject {
    val listed = stops.of(switch)
    val stop = stops.all[at]
    return buildJsonObject {
      put("index", listed.indexOf(at))
      put("count", listed.size)
      put(more.first, more.second)
      put("announcement", stop.says)
      put("focused", stop.json)
    }
  }

  private fun act(line: String, done: String): JsonObject {
    val stops = stops()
    val stop =
      checkNotNull(stops.all.getOrNull(stops.focus)) {
        "no node has screen-reader focus; move it with `next` or `to` first"
      }
    heard()
    app().command("screenreader $line")
    // What the app says to it comes with its next frame.
    Thread.sleep(LIVE_MS)
    val live = heard()
    return buildJsonObject {
      put(done, true)
      put("announcement", stop.says)
      put("focused", stop.json)
      if (live.isNotEmpty()) put("liveAnnouncements", JsonArray(live.map(::JsonPrimitive)))
    }
  }

  private fun scroll(direction: String): JsonObject {
    enable()
    val back = direction.lowercase() in setOf("backward", "up", "left")
    val scrolled =
      try {
        app().command("screenreader scroll ${if (back) "backward" else "forward"}")
        true
      } catch (e: AgloseCommandFailed) {
        if ("usage:" in e.message.orEmpty()) error(OLD)
        // At its end, which the simulator answers too rather than fails.
        if ("does not scroll further" !in e.message.orEmpty()) throw e
        false
      }
    return buildJsonObject {
      put("scrolled", scrolled)
      put("direction", direction)
    }
  }

  private fun report(): JsonObject {
    heard()
    return buildJsonObject {
      put("enabled", enabled)
      put("transcript", JsonArray(transcript.toList()))
      put("unlabelled", JsonArray(unlabelled.values.toList()))
      put("unreachable", JsonArray(unreachable.toList()))
    }
  }

  private fun matches(stop: Stop, label: String?, selector: Map<String, JsonElement>): Boolean {
    fun has(key: String, part: String) =
      stop.json.string(key)?.contains(part, ignoreCase = true) == true
    if (label != null) {
      return has("text", label) || has("desc", label) || stop.label.contains(label, true)
    }
    return selector.all { (key, value) ->
      val want = value.jsonPrimitive.content
      when (key) {
        "text",
        "desc" -> stop.json.string(key) == want
        "textContains" -> has("text", want)
        "descContains" -> has("desc", want)
        "resourceId" ->
          stop.json.string(key).let { it == want || it?.substringAfterLast('/') == want }
        "cls" -> stop.json.string(key)?.endsWith(want.substringAfterLast('.')) == true
        else ->
          (stop.json["flags"] as? JsonArray).orEmpty().contains(JsonPrimitive("clickable")) ==
            want.toBoolean()
      }
    }
  }

  private fun seen(stop: Stop) {
    if (stop.json.boolean("unlabelled") == true) {
      unlabelled.putIfAbsent("${stop.json["resourceId"]} ${stop.json["bounds"]}", stop.json)
    }
  }

  private fun said(text: String, action: String, node: JsonObject? = null) {
    val entry = buildJsonObject {
      put("text", text)
      put("action", action)
      listOf("resourceId", "cls", "unlabelled").forEach { key ->
        node?.get(key)?.let { put(key, it) }
      }
    }
    transcript += entry
    if (transcript.size > KEPT) transcript.removeFirst()
    event(JsonObject(mapOf("event" to JsonPrimitive("screenReader")) + entry))
  }

  /** What the app announced by itself since the last look, which apksim logs beside the stops. */
  private fun heard(): List<String> {
    if (!enabled) return emptyList()
    val fresh =
      LINE.findAll(app().command("screenreader log")).filter { it.groupValues[1].toInt() > logged }
    val out = mutableListOf<String>()
    for (line in fresh) {
      val (number, kind, text) = line.destructured
      logged = number.toInt()
      val action = ANNOUNCED[kind] ?: continue
      val plain = Json.parseToJsonElement("\"$text\"").jsonPrimitive.contentOrNull.orEmpty()
      said(plain, action)
      out += plain
    }
    return out
  }

  companion object {
    val SELECTORS =
      setOf("text", "textContains", "desc", "descContains", "resourceId", "cls", "clickable")

    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "screenReader" to
          setOf("op", "enabled", "switchAccess", "count", "label", "index", "direction") +
            SELECTORS,
      )
    private val ACTS = setOf("clickable", "longClickable", "checked", "unchecked", "editable")
    private val ANNOUNCED = mapOf("announcement" to "announcement", "live" to "liveRegion")
    private val LINE = Regex("#(\\d+) (\\w+) \"((?:[^\"\\\\]|\\\\.)*)\"")
    private const val ON = "screenreader on"
    private const val KEPT = 2_000
    private const val LIVE_MS = 150L
    private const val OLD =
      "this apksim build's screen reader cannot be read; name another with ${AgloseBridge.LAUNCHER_ENV}"
  }
}
