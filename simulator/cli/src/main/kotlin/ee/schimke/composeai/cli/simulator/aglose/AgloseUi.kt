package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * What the system draws around the app: the keyboard, toasts, the lock screen, the navigation bar.
 */
internal class AgloseUi(private val app: () -> AgloseApp) {

  /** The present run's toasts, oldest first, and how far its event feed was read for them. */
  private val toasts = mutableListOf<JsonObject>()
  private var read = 0L

  /** On each start of the app: apksim keeps its events only once asked to. */
  fun started(started: AgloseApp) {
    toasts.clear()
    read = 0
    started.command("events on")
  }

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "keyboard" -> keyboard(request)
      "toasts" -> toasts(request)
      "lockScreen" -> lockScreen(request)
      "navigationBar" -> navigationBar(request)
      else -> error("unreachable: $cmd")
    }

  private fun keyboard(request: JsonObject): JsonObject {
    when (val op = request.string("op") ?: "status") {
      "status" -> {}
      "show" -> {
        // A launch types as with a keyboard plugged in, and shows none of its own until asked.
        act("keyboard soft on")
        act("keyboard show")
      }
      "hide" -> act("keyboard hide")
      else -> throw IllegalArgumentException("keyboard: `op` is status, show or hide, not $op")
    }
    val wanted = mapOf("show" to true, "hide" to false)[request.string("op")]
    // "software keyboard on, showing (642 px)"; it slides in and out after the answer.
    var state = act("keyboard")
    val giveUp = System.nanoTime() + SLIDE_NANOS
    while (wanted != null && (SHOWING in state) != wanted && System.nanoTime() < giveUp) {
      Thread.sleep(50)
      state = act("keyboard")
    }
    val shown = SHOWING.find(state)
    return buildJsonObject {
      put("shown", shown != null)
      put("heightPx", shown?.groupValues?.get(1)?.toInt() ?: 0)
      put("software", "keyboard on" in state)
    }
  }

  private fun toasts(request: JsonObject): JsonObject {
    val feed = Json.parseToJsonElement(act("events $read")).jsonObject
    read = feed.whole("next").toLong()
    feed
      .getValue("events")
      .jsonArray
      .map(JsonElement::jsonObject)
      .filter { it.string("kind") == "toast" }
      .mapTo(toasts) { event ->
        buildJsonObject {
          put("text", event["detail"] ?: JsonNull)
          put("time", event.getValue("timeMs"))
        }
      }
    while (toasts.size > KEPT) toasts.removeFirst()
    val answer = buildJsonObject { put("toasts", JsonArray(toasts.toList())) }
    if (request.boolean("clear") == true) toasts.clear()
    return answer
  }

  private fun lockScreen(request: JsonObject): JsonObject {
    when (val op = request.string("op") ?: "status") {
      "status" -> {}
      "lock",
      "unlock" -> act(op)
      else -> throw IllegalArgumentException("lockScreen: `op` is status, lock or unlock, not $op")
    }
    val locked = " behind=lock " in act("info")
    return buildJsonObject {
      put("locked", locked)
      put("showing", locked)
      // Its lock screen takes no PIN.
      put("secure", false)
    }
  }

  private fun navigationBar(request: JsonObject): JsonObject {
    request.string("mode")?.let { mode ->
      val theirs = MODES[mode]
      require(theirs != null) { "navigationBar: `mode` is ${MODES.keys.joinToString()}, not $mode" }
      act("bars nav $theirs")
    }
    // "status on (shown), nav gesture (shown)"
    val (mode, shown) = BAR.find(act("bars"))?.destructured ?: error("apksim answered no bars")
    return buildJsonObject {
      put("mode", MODES.entries.firstOrNull { it.value == mode }?.key ?: mode)
      put("visible", shown == "shown")
    }
  }

  private fun act(line: String): String = app().command(line)

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "keyboard" to setOf("op"),
        "toasts" to setOf("clear"),
        "lockScreen" to setOf("op"),
        "navigationBar" to setOf("mode"),
      )

    private val MODES = mapOf("gesture" to "gesture", "buttons" to "buttons", "none" to "off")
    private val SHOWING = Regex("showing \\((\\d+) px\\)")
    private val BAR = Regex("nav (\\w+)(?: \\((\\w+)\\))?")
    private const val KEPT = 50
    private const val SLIDE_NANOS = 2_000_000_000L
  }
}
