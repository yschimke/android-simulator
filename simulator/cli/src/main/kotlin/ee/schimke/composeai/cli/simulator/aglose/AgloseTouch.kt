package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * `touch` in apksim's words, for one finger or, as `pointers`, several.
 *
 * apksim times each event as it comes, so `t` is not used, and neither is `history`: samples of the
 * past sent now would be a finger that jumped. It counts its other fingers from the first one's
 * contact, so when that one is lifted before the others its gesture ends, and what the others still
 * do is not sent.
 */
internal class AgloseTouch {
  private class Finger(val id: Int, val x: Int, val y: Int)

  /** The finger that went down first, by the caller's id; null while none is down. */
  private var first: Int? = null

  /** apksim's line for [request]; null when there is nothing for it to do. */
  fun line(request: JsonObject): String? {
    val action = request.required("action")
    val fingers =
      (request["pointers"] as? JsonArray)?.map { finger(it.jsonObject) } ?: listOf(finger(request))
    require(fingers.isNotEmpty()) { "touch: `pointers` is empty" }
    fun changed(): Finger {
      val index = request.int("pointerIndex") ?: fingers.lastIndex
      return requireNotNull(fingers.getOrNull(index)) { "touch: no pointer $index" }
    }
    return when (action) {
      "down" -> fingers.first().let { "touch down ${it.x} ${it.y}".also { _ -> first = it.id } }
      "up",
      "cancel" -> {
        // apksim ended the gesture with its first finger already, if that went before this one.
        val over = first == null && "pointers" in request
        first = null
        if (over) null else "touch $action ${fingers.first().x} ${fingers.first().y}"
      }
      "pointerDown" -> {
        val finger = changed()
        if (first == null) null else "touch second-down ${finger.x} ${finger.y} ${number(finger)}"
      }
      "pointerUp" -> {
        val finger = changed()
        when (first) {
          null -> null
          finger.id -> "touch up ${finger.x} ${finger.y}".also { first = null }
          else -> "touch second-up ${finger.x} ${finger.y} ${number(finger)}"
        }
      }
      "move" -> {
        val several = "pointers" in request
        val lead = if (several) fingers.find { it.id == first } else fingers.first()
        lead?.let {
          val others = fingers.filter { other -> other !== it }
          "touch move ${it.x} ${it.y}" +
            others.joinToString("") { other -> " ${number(other)} ${other.x} ${other.y}" }
        }
      }
      else ->
        throw IllegalArgumentException(
          "touch: `action` is down, pointerDown, move, pointerUp, up or cancel, not $action",
        )
    }
  }

  private fun finger(place: JsonObject) =
    Finger(place.int("id") ?: 0, place.whole("x"), place.whole("y"))

  /** apksim's id of a finger that is not the first, whose own is always 0. */
  private fun number(finger: Finger): Int = if (finger.id == 0) checkNotNull(first) else finger.id

  companion object {
    val FIELDS: Set<String> = setOf("action", "x", "y", "pointers", "pointerIndex", "t", "history")
  }
}
