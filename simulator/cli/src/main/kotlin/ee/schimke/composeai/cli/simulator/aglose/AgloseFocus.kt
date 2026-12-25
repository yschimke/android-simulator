package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** `focus`: goes through the app with a keyboard's Tab, and says where that leads. */
internal class AgloseFocus(
  /** apksim's `ui tree`, whose nodes say which of them has the keyboard's focus. */
  private val tree: () -> JsonObject,
  /** The screen's accessibility nodes in the control channel's shape, by their id in apksim. */
  private val nodes: () -> Map<String, JsonObject>,
  private val app: () -> AgloseApp,
) {
  /** By what each is about, so that one is told once. */
  private val traps = LinkedHashMap<String, JsonObject>()
  private val invisible = LinkedHashMap<String, JsonObject>()
  private val unreachable = mutableListOf<JsonObject>()

  private class Focused(val key: String, val labels: List<String>, val json: JsonObject) {
    val label = labels.firstOrNull() ?: json.string("resourceId") ?: json.string("cls") ?: key
    val visible = json.boolean("visible") == true
    val editable = json.boolean("editable") == true
  }

  fun handle(request: JsonObject): JsonObject =
    when (val op = request.string("op")?.lowercase() ?: "current") {
      "current",
      "status" -> buildJsonObject { put("focused", focused()?.json ?: JsonNull) }
      "next" -> press("key TAB", request)
      "previous",
      "prev" -> press("key TAB 1 shift", request)
      "direction" -> {
        val to = request.string("direction")?.lowercase()
        require(to in DIRECTIONS) { "direction: `direction` is ${DIRECTIONS.joinToString()}" }
        press("key DPAD_${to!!.uppercase()}", request)
      }
      "to" -> to(request)
      "activate",
      "click" -> activate(request)
      "audit" -> audit(request.int("maxSteps") ?: MAX_STEPS)
      "report" -> report()
      "clear" -> {
        traps.clear()
        invisible.clear()
        unreachable.clear()
        report()
      }
      else ->
        throw IllegalArgumentException(
          "focus has no op $op: current, next, previous, direction, to, activate, audit, report, " +
            "clear",
        )
    }

  private fun press(key: String, request: JsonObject): JsonObject {
    val before = focused()
    var after = before
    repeat((request.int("count") ?: 1).coerceAtLeast(1)) { after = pressed(key, after) }
    return buildJsonObject {
      put("moved", after != null && after?.key != before?.key)
      put("focused", after?.json ?: JsonNull)
    }
  }

  /** Presses [key], from [before]. The tree has where that led once the app has drawn it. */
  private fun pressed(key: String, before: Focused?): Focused? {
    app().command(key)
    val giveUp = System.nanoTime() + MOVE_NANOS
    var at = focused()
    while (at?.key == before?.key && System.nanoTime() < giveUp) {
      Thread.sleep(FRAME_MS)
      at = focused()
    }
    return at
  }

  private fun to(request: JsonObject): JsonObject {
    val label = request.string("label")
    val selector = request.filterKeys { it in SELECTORS }
    require(label != null || selector.isNotEmpty()) { "to: a `label` or a selector is required" }
    val reached = LinkedHashMap<String, Focused>()
    var at = focused()
    var stuck = 0
    for (step in 0..(request.int("maxSteps") ?: MAX_STEPS)) {
      if (step > 0) {
        val next = pressed("key TAB", at) ?: continue
        if (next.key == at?.key) {
          if (++stuck < 2) continue
          trapped(next)
          break
        }
        stuck = 0
        at = next
      }
      val now = at ?: continue
      if (matches(now, label, selector)) {
        return buildJsonObject {
          put("steps", step)
          put("focused", now.json)
        }
      }
      // All the way around.
      if (reached.put(now.key, now) != null) break
    }
    val target = label?.let { "\"$it\"" } ?: JsonObject(selector).toString()
    unreachable += buildJsonObject {
      put("target", target)
      put("mode", "keyboard")
      put("reachedCount", reached.size)
    }
    error(
      "$target is unreachable by keyboard Tab traversal; reached: " +
        reached.values.map(Focused::label),
    )
  }

  private fun activate(request: JsonObject): JsonObject {
    val at = checkNotNull(focused()) { "no control has keyboard focus to activate" }
    val key = request.string("key")?.uppercase() ?: "ENTER"
    require(key in KEYS) { "activate: `key` is ${KEYS.joinToString()}, not $key" }
    // A text field is ready for typing: Enter would submit it.
    val typing = at.editable && request.boolean("forceKey") != true
    if (!typing) app().command("key $key")
    return buildJsonObject {
      put("activated", true)
      put("focused", at.json)
      put("via", if (typing) "focus" else key)
    }
  }

  private fun audit(maxSteps: Int): JsonObject {
    val order = LinkedHashMap<String, Focused>()
    val stuck = mutableListOf<JsonObject>()
    var last = focused()
    var again = 0
    for (step in 1..maxSteps) {
      val at = pressed("key TAB", last) ?: continue
      if (at.key == last?.key) {
        if (++again == 2) {
          stuck += trapped(at)
          break
        }
        continue
      }
      again = 0
      last = at
      if (order.putIfAbsent(at.key, at) != null) break
    }
    return buildJsonObject {
      put("count", order.size)
      put("nodes", JsonArray(order.values.map(Focused::json)))
      put("focusTraps", JsonArray(stuck))
      put("invisibleFocus", JsonArray(order.values.filter { !it.visible }.map(Focused::json)))
    }
  }

  private fun trapped(at: Focused): JsonObject = buildJsonObject {
    put("node", at.json)
    put("reason", "Tab focus trapped on ${at.label}")
  }
    .also { traps[at.key] = it }

  private fun report(): JsonObject = buildJsonObject {
    put("focusTraps", JsonArray(traps.values.toList()))
    put("invisibleFocus", JsonArray(invisible.values.toList()))
    put("unreachable", JsonArray(unreachable.toList()))
  }

  /** The control that the keyboard's keys go to, or null when none has them. */
  private fun focused(): Focused? {
    val tree = tree()
    val window =
      tree.getValue("windows").jsonArray.map(JsonElement::jsonObject).lastOrNull {
        it.boolean("focused") == true
      } ?: return null
    val node = deepest(window) ?: return null
    val key = node.string("id") ?: return null
    val shown = nodes()[node.string("a11y") ?: key]
    val own = own(node)
    val labels = own.ifEmpty { children(node).flatMap(::inside) }
    val (left, top, right, bottom) =
      node.getValue("bounds").jsonArray.map { it.jsonPrimitive.int() }
    val display = tree.getValue("display").jsonObject
    val visible =
      right > left &&
        bottom > top &&
        right > 0 &&
        bottom > 0 &&
        left < display.whole("width") &&
        top < display.whole("height")
    val json = buildJsonObject {
      put("key", key)
      shown?.forEach { (name, value) -> put(name, value) }
      // A Compose button's text is its child's.
      if (shown?.get("text") == null && shown?.get("desc") == null) {
        labels.firstOrNull()?.let { put("text", it) }
      }
      put("visible", visible)
      put("editable", (shown?.get("flags") as? JsonArray).orEmpty().contains(EDITABLE))
      put("bounds", node.getValue("bounds"))
    }
    return Focused(key, labels, json).also { if (!visible) invisible.putIfAbsent(key, json) }
  }

  private fun deepest(node: JsonObject): JsonObject? {
    for (child in children(node)) deepest(child)?.let {
      return it
    }
    // The view around Compose's nodes has the focus for them, and has none itself.
    if (node.string("type") == "window" || "compose" in node) return null
    return node.takeIf {
      it.boolean("focused") == true || (it["semantics"] as? JsonObject)?.boolean("focused") == true
    }
  }

  private fun children(node: JsonObject): List<JsonObject> =
    (node["children"] as? JsonArray).orEmpty().map(JsonElement::jsonObject)

  private fun own(node: JsonObject): List<String> {
    val said = (node["semantics"] as? JsonObject) ?: node
    return LABELS.mapNotNull { said.string(it) ?: node.string(it) }.filter(String::isNotEmpty)
  }

  private fun inside(node: JsonObject): List<String> = own(node) + children(node).flatMap(::inside)

  private fun matches(
    node: Focused,
    label: String?,
    selector: Map<String, JsonElement>,
  ): Boolean {
    if (label != null) return node.labels.any { it.contains(label, ignoreCase = true) }
    return selector.all { (key, value) ->
      val want = value.jsonPrimitive.content
      val has = node.json.string(key.removeSuffix("Contains"))
      when (key) {
        "textContains",
        "descContains" -> has?.contains(want, ignoreCase = true) == true
        "resourceId" -> has == want || has?.substringAfterLast('/') == want
        "cls" -> has?.endsWith(want.substringAfterLast('.')) == true
        else -> has == want
      }
    }
  }

  companion object {
    private val SELECTORS =
      setOf("text", "textContains", "desc", "descContains", "resourceId", "cls")

    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "focus" to
          setOf("op", "count", "direction", "label", "maxSteps", "key", "forceKey") + SELECTORS,
      )
    private val DIRECTIONS = listOf("up", "down", "left", "right")
    private val KEYS = listOf("ENTER", "SPACE", "DPAD_CENTER")
    private val LABELS = listOf("desc", "text", "hint")
    private val EDITABLE = JsonPrimitive("editable")
    private const val MAX_STEPS = 64
    private const val FRAME_MS = 20L
    private const val MOVE_NANOS = 200_000_000L
  }
}
