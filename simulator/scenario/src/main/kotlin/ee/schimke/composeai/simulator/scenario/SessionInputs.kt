package ee.schimke.composeai.simulator.scenario

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.hypot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * What someone driving a session did, for the others in it: a person sees where an agent tapped,
 * and an agent hears what the person did, as `{"event":"input","by":…,"cmd":"tap","x":…,"y":…}`.
 *
 * A touch's samples are told once, as the tap, long press or swipe they made; reads and waits are
 * not told at all; and typed text is told by its length, since it may be a password.
 */
class SessionInputs(private val clock: () -> Long = System::currentTimeMillis) {
  private class Touch(val x: Double, val y: Double, val atMillis: Long, val t: Double?)

  private val touches = ConcurrentHashMap<List<String?>, Touch>()

  /**
   * [message], a control command that [who] sent to [device] and that worked with [result], as the
   * fields of an `input` event; null when there is nothing to tell. [who] only keeps one driver's
   * touches apart from another's.
   */
  fun describe(
    who: String,
    device: String?,
    message: JsonObject,
    result: JsonObject? = null,
  ): Map<String, JsonElement>? {
    val cmd = message.text("cmd") ?: return null
    fun of(vararg keys: String): Map<String, JsonElement> = buildMap {
      put("cmd", JsonPrimitive(cmd))
      for (key in listOf(*keys, "display")) message[key]?.let { put(key, it) }
    }
    return when (cmd) {
      "touch" -> gesture(who, device, message)
      "tap",
      "longPress" ->
        of("text", "textContains", "desc", "descContains", "resourceId") +
          // By selector, where it landed is in the answer.
          listOf("x", "y").mapNotNull { k -> (message[k] ?: result?.get(k))?.let { k to it } }
      "text" -> of() + ("length" to JsonPrimitive(message.text("text").orEmpty().length))
      in SETTINGS -> {
        val keys = SETTINGS.getValue(cmd)
        if (keys.none { it in message }) null else of(*keys.toTypedArray())
      }
      in ACTIONS -> of(*ACTIONS.getValue(cmd).toTypedArray())
      else -> null
    }
  }

  /** A touch as it ends: a tap, a long press, or a swipe from where it began. */
  private fun gesture(
    who: String,
    device: String?,
    message: JsonObject,
  ): Map<String, JsonElement>? {
    val key = listOf(who, device, message["display"]?.toString())
    val x = message.number("x")
    val y = message.number("y")
    return when (message.text("action")) {
      "move" -> null
      "down" -> {
        if (x != null && y != null && touches.size < MAX_TOUCHES) {
          touches[key] = Touch(x, y, clock(), message.number("t"))
        }
        null
      }
      "up" -> {
        val down = touches.remove(key) ?: return null
        val moved = x != null && y != null && hypot(x - down.x, y - down.y) > SLOP_PX
        buildMap {
          if (moved) {
            put("cmd", JsonPrimitive("swipe"))
            put("x1", JsonPrimitive(down.x))
            put("y1", JsonPrimitive(down.y))
            put("x2", JsonPrimitive(x))
            put("y2", JsonPrimitive(y))
          } else {
            // By the client's own clock where it says (`t`), as the app is told it: a slow frame
            // between the two would make a tap look held.
            val t = message.number("t")
            val held =
              if (t != null && down.t != null) t - down.t else clock() - down.atMillis.toDouble()
            put("cmd", JsonPrimitive(if (held >= LONG_PRESS_MILLIS) "longPress" else "tap"))
            put("x", JsonPrimitive(down.x))
            put("y", JsonPrimitive(down.y))
          }
          message["display"]?.let { put("display", it) }
        }
      }
      else -> {
        touches.remove(key)
        null
      }
    }
  }

  private companion object {
    const val MAX_TOUCHES = 64
    const val SLOP_PX = 16.0
    const val LONG_PRESS_MILLIS = 500L

    /** Commands that act each time they are sent, and what of them to tell. */
    val ACTIONS =
      mapOf(
        "swipe" to listOf("x1", "y1", "x2", "y2"),
        "key" to listOf("key", "longPress"),
        "back" to emptyList(),
        "home" to emptyList(),
        "launch" to emptyList(),
        "startActivity" to emptyList(),
        "recreate" to emptyList(),
        "restart" to emptyList(),
        "update" to emptyList(),
        "reload" to emptyList(),
        "kill" to emptyList(),
        "forceStop" to emptyList(),
        "clearData" to emptyList(),
        "drawer" to listOf("action"),
        "notifications" to listOf("op"),
      )

    /** Settings that a command without its argument only reads. */
    val SETTINGS =
      mapOf(
        "uimode" to listOf("night"),
        "fontScale" to listOf("value"),
        "posture" to listOf("value"),
        "fold" to listOf("value", "angle"),
        "device" to listOf("value"),
        "resize" to listOf("widthDp", "heightDp"),
        "rotate" to listOf("value"),
        "touchpad" to listOf("gesture"),
      )

    fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull
  }
}
