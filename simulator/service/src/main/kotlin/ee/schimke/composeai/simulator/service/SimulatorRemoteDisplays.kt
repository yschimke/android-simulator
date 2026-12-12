package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamSender
import ee.schimke.composeai.rcplayer.editstream.RcStreamSource
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.simulator.displaylist.rc.DisplayListImages
import ee.schimke.composeai.simulator.displaylist.rc.DisplayListRc
import java.util.concurrent.CopyOnWriteArraySet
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
 *
 * A viewer that holds the screen open (`displayList.rcstream`) plays it as an RC stream
 * (rc-players' `RC_STREAM.md`): the display keeps one [RcStreamSource], each document a version of
 * it, and each viewer has a sender of it that sends the first version whole and each one after as a
 * changeset from the version that viewer holds. The source is not thread-safe: use it, and its
 * senders, only in [locked].
 */
internal class SimulatorRemoteDisplay(private val prefix: String) {
  val images = DisplayListImages(prefix)

  /** Every image this display's documents may name, by the URL they name it with. */
  fun imagesByUrl(): Map<String, ByteArray> = images.all().mapKeys { (sha, _) -> "$prefix$sha.png" }

  private val writer = DisplayListRc(images::image, images::font)
  private var primed = false
  /** The last frame's `stream` and `seq`; null when it had none. */
  private var last: Pair<Long, Long>? = null
  private val source = RcStreamSource()
  /** Whether [source] has a version yet, which a new viewer's sender starts with. */
  private var published = false

  /** What each open stream of this display runs when the device's screen has changed. */
  private val watchers = CopyOnWriteArraySet<() -> Unit>()

  /**
   * Runs [onChange] each time the session caches a new frame of this display's device, until the
   * returned handle is closed: a stream publishes on the frame the session already took, rather
   * than waiting for its own poll to find it.
   */
  fun watch(onChange: () -> Unit): AutoCloseable {
    watchers += onChange
    return AutoCloseable { watchers -= onChange }
  }

  /** The device's screen has changed: wakes every stream watching it. */
  fun changed() {
    for (watcher in watchers) watcher()
  }

  /** [block] with this display's stream, which no other thread uses meanwhile. */
  fun <T> locked(block: (RcStreamSource) -> T): T = synchronized(this) { block(source) }

  /** A sender of this display's stream, for one more viewer; [RcStreamSender.close] it after. */
  fun connect(): RcStreamSender = locked { it.connect() }

  /**
   * The device's screen now, as the newest version of this display's stream: what [sender] sends
   * its viewer now (nothing while it waits on the viewer's acks), or null when the device gave no
   * frame.
   */
  fun publish(
    sender: RcStreamSender,
    displayList: (reset: Boolean) -> JsonObject?,
  ): List<RcStreamMessage.Downstream>? =
    synchronized(this) {
      val document = document(displayList) ?: return null
      source.update(RcWireIndex.of(document))
      published = true
      sender.pending()
    }

  /**
   * The device's screen now as the stream's first version, before any viewer's stream asks; false
   * when there is one already or the device gave no frame. A viewer's sender starts with it, and
   * the stream's own first publish follows with any change since.
   */
  fun prewarm(displayList: (reset: Boolean) -> JsonObject?): Boolean =
    synchronized(this) {
      if (published) return false
      val document = document(displayList) ?: return false
      source.update(RcWireIndex.of(document))
      published = true
      true
    }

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
