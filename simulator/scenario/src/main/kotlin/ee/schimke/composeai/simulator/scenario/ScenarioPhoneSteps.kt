package ee.schimke.composeai.simulator.scenario

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The scenario steps a phone app needs ([ScenarioRunner]): a tap on a label, waiting for a label or
 * an event, and the browser in each `--browser` mode.
 *
 * Labels follow the clients' rules (`Simulator.find` / `tap` in `clients/python` and
 * `:simulator-testing`): a node's text, else its content description, else a text or description
 * containing it; with several matches `index` chooses, `-1` the last (a card's button after its
 * title of the same text).
 */
class ScenarioPhoneSteps(
  private val transport: ScenarioRunner.Transport,
  /** The launch's `--browser` mode: `none`, `script`, `host` or `device`. */
  private val browserMode: String,
  private val clock: () -> Long = System::currentTimeMillis,
  /** The launch topology's device aliases, read as each event wait runs ([fromDevice]). */
  private val aliases: () -> Map<String, String> = { emptyMap() },
) {

  /** Where a step acts: its `device` and, when it gives a number, its `display`. */
  data class Target(val device: String?, val display: Int?) {
    fun into(map: MutableMap<String, JsonElement>) {
      device?.let { map["device"] = JsonPrimitive(it) }
      display?.let { map["display"] = JsonPrimitive(it) }
    }
  }

  fun send(cmd: String, args: Map<String, JsonElement>, target: Target): JsonObject {
    val map = LinkedHashMap<String, JsonElement>()
    map["cmd"] = JsonPrimitive(cmd)
    map.putAll(args)
    target.into(map)
    val reply = transport.send(JsonObject(map))
    if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
      val err = (reply["error"] as? JsonPrimitive)?.contentOrNull ?: reply.toString()
      throw IllegalStateException("command '$cmd' failed: $err")
    }
    return (reply["result"] as? JsonObject) ?: reply
  }

  /** The nodes [target] names and the selector that found them; null when none is shown. */
  fun find(spec: JsonElement, target: Target): Pair<Map<String, JsonElement>, JsonArray>? {
    for (selector in selectorsFor(spec)) {
      val nodes = send("find", selector, target)["nodes"] as? JsonArray ?: continue
      if (nodes.isNotEmpty()) return selector to nodes
    }
    return null
  }

  /**
   * `tap: "Connect"` or `tap: { label: "Connect", index: -1, optional: true, settle: false }`.
   * Waits for the screen to settle afterwards (`settle: false` not to, a number for its most ms).
   * An `optional` tap on a label that isn't shown does nothing ("Grant permission" when shown).
   */
  fun tap(spec: JsonElement, target: Target): JsonObject? {
    val obj = spec as? JsonObject
    val index = (obj?.get("index") as? JsonPrimitive)?.intOrNull
    val optional = (obj?.get("optional") as? JsonPrimitive)?.booleanOrNull == true
    val found = find(spec, target)
    if (found == null) {
      if (optional) return null
      throw IllegalStateException("nothing to tap for ${describe(spec)}; ${screen(target)}")
    }
    val (selector, nodes) = found
    val chosen = Math.floorMod(index ?: 0, nodes.size)
    val reply = send("tap", selector + ("index" to JsonPrimitive(chosen)), target)
    settle(obj?.get("settle"), target)
    return reply
  }

  /**
   * `noTrackingBeforeConsent: "Accept"` or `noTrackingBeforeConsent: { label: "Accept", allowHosts:
   * [...], extraTrackerHosts: [...] }` or `noTrackingBeforeConsent: true`: checks that no canary
   * egress or request to a known tracker host has left before consent is accepted; fails with the
   * offending destinations/SDKs if any did. When a consent label is given, taps it and marks
   * consent granted on the simulator.
   */
  fun noTrackingBeforeConsent(spec: JsonElement, target: Target): JsonObject {
    val obj = spec as? JsonObject
    val label =
      when {
        spec is JsonPrimitive && spec.isString -> spec.content
        obj != null ->
          (obj["label"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["consentLabel"] as? JsonPrimitive)?.contentOrNull
        else -> null
      }
    val scanArgs = LinkedHashMap<String, JsonElement>()
    scanArgs["scan"] = JsonPrimitive(true)
    obj?.get("allowHosts")?.let { scanArgs["allowHosts"] = it }
    obj?.get("extraTrackerHosts")?.let { scanArgs["extraTrackerHosts"] = it }
    val status = send("privacy", scanArgs, target)
    if ((status["enabled"] as? JsonPrimitive)?.booleanOrNull != true) {
      throw IllegalStateException(
        "noTrackingBeforeConsent requires privacy auditing: launch with --privacy-canaries (or a privacy --state section)",
      )
    }
    val violations = (status["preConsentViolations"] as? JsonArray).orEmpty()
    if (violations.isNotEmpty()) {
      val details =
        violations.take(10).joinToString("; ") { el ->
          val v = el as? JsonObject ?: return@joinToString el.toString()
          val summary = (v["summary"] as? JsonPrimitive)?.contentOrNull
          if (summary != null) {
            summary
          } else {
            val sdk =
              ((v["sdk"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull ?: "unknown"
            val dest = (v["destination"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
            val detail = (v["detail"] as? JsonPrimitive)?.contentOrNull
            if (detail != null) "$sdk -> $dest ($detail)" else "$sdk -> $dest"
          }
        }
      throw IllegalStateException(
        "noTrackingBeforeConsent failed (${violations.size} pre-consent violation(s)): $details",
      )
    }
    if (!label.isNullOrEmpty()) {
      tap(JsonPrimitive(label), target)
      send(
        "privacy",
        mapOf("consentGranted" to JsonPrimitive(true), "consentLabel" to JsonPrimitive(label)),
        target,
      )
    }
    return status
  }

  /** After an action: `wait until:still`, unless [settle] is `false`; a number is its most ms. */
  fun settle(settle: JsonElement?, target: Target, defaultMs: Long = SETTLE_MS) {
    val p = settle as? JsonPrimitive
    if (p?.booleanOrNull == false) return
    val ms = p?.longOrNull ?: defaultMs
    send("wait", mapOf("until" to JsonPrimitive("still"), "ms" to JsonPrimitive(ms)), target)
  }

  /**
   * `waitFor: "SimNode"`, `waitFor: { label: "SimNode", timeoutMs: 40000 }`, `waitFor: { text: …,
   * gone: true }` or `waitFor: { event: gatt, op: write, new: true }`: polls, letting the app run
   * half a second between looks, until the label is shown (or gone) or the event has come, else
   * fails with what the screen shows. An event's other keys must match its fields; `new` counts
   * only events after [eventsBefore] (the step's start).
   */
  fun waitFor(spec: JsonElement, target: Target, eventsBefore: Int): JsonObject {
    val obj = spec as? JsonObject
    val timeoutMs = (obj?.get("timeoutMs") as? JsonPrimitive)?.longOrNull ?: WAIT_TIMEOUT_MS
    val pollMs = (obj?.get("pollMs") as? JsonPrimitive)?.longOrNull ?: POLL_MS
    val deadline = clock() + timeoutMs
    val eventName = (obj?.get("event") as? JsonPrimitive)?.contentOrNull
    if (eventName != null) {
      val fresh = (obj["new"] as? JsonPrimitive)?.booleanOrNull == true
      val fields = JsonObject(obj.filterKeys { it !in WAIT_KEYS })
      while (true) {
        val events = transport.events().let { if (fresh) it.drop(eventsBefore) else it }
        events
          .firstOrNull {
            (it["event"] as? JsonPrimitive)?.contentOrNull == eventName &&
              fromDevice(it, target.device, aliases()) &&
              ScenarioRunner.subsetMatches(it, fields)
          }
          ?.let {
            return it
          }
        if (clock() > deadline) {
          throw IllegalStateException(
            "no $eventName event${if (fields.isEmpty()) "" else " $fields"} in $timeoutMs ms",
          )
        }
        send("wait", mapOf("ms" to JsonPrimitive(pollMs)), target)
      }
    }
    val gone = (obj?.get("gone") as? JsonPrimitive)?.booleanOrNull == true
    while (true) {
      val found = find(spec, target)
      if (gone && found == null) return JsonObject(mapOf("gone" to JsonPrimitive(true)))
      if (!gone && found != null) return JsonObject(mapOf("nodes" to found.second))
      if (clock() > deadline) {
        throw IllegalStateException(
          "${describe(spec)} is ${if (gone) "still" else "not"} shown after $timeoutMs ms; " +
            screen(target),
        )
      }
      send("wait", mapOf("ms" to JsonPrimitive(pollMs)), target)
    }
  }

  /**
   * A `browser` step, in the launch's mode:
   * - `url`, `cancel`, `answer` (`--browser script`'s page; `device` opens `url`) and `op`
   *   (`host`'s `fill`, `click`, `wait`, `eval`, …) go to the `browser` command as they are;
   * - `fill: <target>, value: …` and `click: <target>` work the page: in `host` the target is a CSS
   *   selector (the broker's `text=…` too), in `device` a label or selector on the device's browser
   *   screen, tapped, then the text typed;
   * - `waitFor: open` (or `{ op: return, … }`) waits for that `browser` event.
   */
  fun browser(spec: JsonObject, target: Target, eventsBefore: Int): JsonObject? {
    val waitOp = spec["waitFor"]
    if (waitOp != null) {
      val fields = LinkedHashMap<String, JsonElement>()
      fields["event"] = JsonPrimitive("browser")
      when (waitOp) {
        is JsonPrimitive -> fields["op"] = waitOp
        is JsonObject -> fields.putAll(waitOp)
        else -> throw IllegalArgumentException("browser waitFor takes an op or an object")
      }
      spec["timeoutMs"]?.let { fields["timeoutMs"] = it }
      spec["new"]?.let { fields["new"] = it }
      return waitFor(JsonObject(fields), target, eventsBefore)
    }
    val fill = spec["fill"]
    val click = spec["click"]
    if (fill == null && click == null) {
      return send("browser", spec.filterKeys { it !in STEP_KEYS }, target)
    }
    val element = fill ?: click!!
    val value = spec["value"] ?: spec["text"]
    if (fill != null && value == null) throw IllegalArgumentException("browser fill takes value")
    return when (browserMode) {
      BROWSER_HOST -> {
        val selector =
          (element as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException("--browser host: fill and click take a CSS selector")
        val args = LinkedHashMap<String, JsonElement>()
        args["op"] = JsonPrimitive(if (fill != null) "fill" else "click")
        args["selector"] = JsonPrimitive(selector)
        value?.let { args["value"] = it }
        spec["tab"]?.let { args["tab"] = it }
        spec["timeoutMs"]?.let { args["timeoutMs"] = it }
        send("browser", args, target)
      }
      BROWSER_DEVICE -> {
        val tapped = tap(element, target)
        if (fill != null) {
          send("text", mapOf("text" to value!!), target)
          settle(spec["settle"], target)
        }
        tapped
      }
      else ->
        throw IllegalStateException(
          "browser ${if (fill != null) "fill" else "click"} needs --browser host or device " +
            "(this run's is $browserMode): set `browser:` in the scenario or its fixture's launch",
        )
    }
  }

  /** What the screen shows, for a failure's message: its texts and descriptions. */
  fun screen(target: Target): String {
    val texts = runCatching {
      texts(send("hierarchy", mapOf("flat" to JsonPrimitive(true)), target))
    }
    return texts.fold(
      { "the screen has ${it.take(40)}" },
      { "and the hierarchy failed: ${it.message}" },
    )
  }

  companion object {
    const val SETTLE_MS = 3000L
    const val WAIT_TIMEOUT_MS = 20_000L
    const val POLL_MS = 500L

    private val SELECTOR_KEYS =
      setOf("text", "desc", "textContains", "descContains", "resourceId", "cls", "clickable")
    private val WAIT_KEYS = setOf("event", "timeoutMs", "pollMs", "new")
    private val STEP_KEYS = setOf("settle", "device")

    /**
     * Whether [event] is [device]'s: in a paired launch an event names its device (`watch`, or
     * `phone/<package>` for one of a device's apps). A step without a device, or an event that
     * names none (a one-device launch), matches. [aliases] are the topology's
     * ([LaunchTopology.names], as `PairedLaunch` routes commands): a package or a device standing
     * for an app's name, so `device: com.example` matches that app's `phone` or
     * `phone/com.example`.
     */
    fun fromDevice(
      event: JsonObject,
      device: String?,
      aliases: Map<String, String> = emptyMap(),
    ): Boolean {
      if (device == null) return true
      val from = (event["device"] as? JsonPrimitive)?.contentOrNull ?: return true
      return listOfNotNull(device, aliases[device]).any { from == it || from.startsWith("$it/") }
    }

    /** The selectors to try in order for a label, or the one a selector object gives. */
    fun selectorsFor(spec: JsonElement): List<Map<String, JsonElement>> {
      val label =
        when (spec) {
          is JsonPrimitive -> spec.contentOrNull
          is JsonObject -> (spec["label"] as? JsonPrimitive)?.contentOrNull
          else -> null
        }
      if (label != null) {
        return listOf("text", "desc", "textContains", "descContains").map {
          mapOf(it to JsonPrimitive(label))
        }
      }
      val selector = (spec as? JsonObject)?.filterKeys { it in SELECTOR_KEYS }.orEmpty()
      require(selector.isNotEmpty()) {
        "a label step takes a label or a selector (${SELECTOR_KEYS.joinToString(", ")}): $spec"
      }
      return listOf(selector)
    }

    fun describe(spec: JsonElement): String =
      when (spec) {
        is JsonPrimitive -> "\"${spec.content}\""
        is JsonObject ->
          (spec["label"] as? JsonPrimitive)?.contentOrNull?.let { "\"$it\"" }
            ?: JsonObject(spec.filterKeys { it in SELECTOR_KEYS }).toString()
        else -> spec.toString()
      }

    /** Each node's text or description, in hierarchy order. */
    fun texts(hierarchy: JsonElement): List<String> {
      val out = mutableListOf<String>()
      fun walk(el: JsonElement) {
        when (el) {
          is JsonObject -> {
            if ("bounds" in el) {
              for (key in listOf("text", "desc")) {
                (el[key] as? JsonPrimitive)
                  ?.takeIf { it !is JsonNull }
                  ?.contentOrNull
                  ?.takeIf { it.isNotBlank() }
                  ?.let(out::add)
              }
            }
            el.values.forEach(::walk)
          }
          is JsonArray -> el.forEach(::walk)
          else -> {}
        }
      }
      walk(hierarchy)
      return out
    }

    /** Google Play services' own service intents, which every app using it sends at startup. */
    private val PLAY_SERVICES_NOISE = setOf("com.google.android.gms", "com.android.vending")

    /** The `error` events that are the app's ([PLAY_SERVICES_NOISE] left out), as the clients'. */
    fun appErrors(events: List<JsonObject>): List<JsonObject> = events.filter { event ->
      if ((event["event"] as? JsonPrimitive)?.contentOrNull != "error") return@filter false
      val kind = (event["kind"] as? JsonPrimitive)?.contentOrNull
      val intent = event["intent"] as? JsonObject
      val pkg =
        (intent?.get("package") as? JsonPrimitive)?.contentOrNull
          ?: (intent?.get("component") as? JsonPrimitive)?.contentOrNull?.substringBefore('/')
      !(kind in setOf("startService", "bindService") && pkg in PLAY_SERVICES_NOISE)
    }
  }
}
