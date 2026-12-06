package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.displaylist.rc.DisplayListImages
import ee.schimke.composeai.simulator.displaylist.rc.DisplayListRc
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Experimental: a device's screen as a Remote Compose document (the viewer's `?render=rc`), drawn
 * by the page's Remote Compose player rather than shown as a picture. Each document is the device's
 * `displayList` frame (`docs/design/SIMULATOR_DISPLAY_LISTS.md`) written as Remote Compose
 * (`:simulator-displaylist-rc`); its images are URLs addressed by their content, served from here,
 * so a document refers to the images a player has already fetched rather than carrying them.
 *
 * The service keeps each image the device sends once. A display's images go to whichever reader
 * takes the frame they are first in, so when another reader of the same display (a `displayList`
 * command, a viewer's stream) took a frame, its new or changed images are missed here: the service
 * sees that by the gap in the frames' numbers (`stream`, `seq`), or by a frame naming an image it
 * never had, and asks again from scratch (`reset`).
 */
internal class SimulatorRemoteDisplay(prefix: String) {
  val images = DisplayListImages(prefix)
  private val writer = DisplayListRc(images::image)
  private var primed = false
  /** The last frame's `stream` and `seq`; null when it had none. */
  private var last: Pair<Long, Long>? = null

  /** The device's screen now, as a document; null when the device gave no frame. */
  fun document(displayList: (reset: Boolean) -> JsonObject?): ByteArray? =
    synchronized(this) {
      var frame = displayList(!primed) ?: return null
      if (primed && !follows(frame)) frame = displayList(true) ?: return null
      if (frame["seq"]?.toString() == "1") images.restart()
      images.take(frame)
      if (!knowsAll(frame)) {
        frame = displayList(true) ?: return null
        images.restart()
        images.take(frame)
      }
      primed = true
      last = number(frame)
      writer.document(frame)
    }

  private fun number(frame: JsonObject): Pair<Long, Long>? {
    val stream = (frame["stream"] as? JsonPrimitive)?.longOrNull ?: return null
    val seq = (frame["seq"] as? JsonPrimitive)?.longOrNull ?: return null
    return stream to seq
  }

  /** Whether [frame] is the one after the last in its display's stream: none was taken between. */
  private fun follows(frame: JsonObject): Boolean {
    val previous = last ?: return true
    return number(frame) == previous.first to previous.second + 1
  }

  private fun knowsAll(frame: JsonObject): Boolean =
    frame["ops"]?.jsonArray.orEmpty().all { element ->
      val op = element as? JsonArray ?: return@all true
      val id =
        when ((op.firstOrNull() as? JsonPrimitive)?.content) {
          "image" -> op.getOrNull(1)
          "raster" -> op.getOrNull(5)
          else -> null
        }
      id == null || images.image(id.jsonPrimitive.content) != null
    }

  companion object {
    /** Where [device]'s images are served in [session]: by a token that grants only them. */
    fun imagePrefix(session: SimulatorSessions.Session, device: SimulatorDevice): String =
      "$SIMULATOR_API/sessions/${session.id}/displayList/${device.id}/${session.remoteImageToken}/"
  }
}
