package ee.schimke.composeai.simulator.displaylist.rc

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * An image a document draws: where the player fetches it, and its size in pixels. With [png], the
 * document carries the image itself rather than its URL.
 */
class RcImage(val url: String, val width: Int, val height: Int, val png: ByteArray? = null)

/**
 * A display's images, as its displaylist/1 frames send them: each frame's new images by id (a frame
 * sends an image once and later frames refer to it), kept until a frame says no later frame uses it
 * (`dropped`, which takes effect from the next frame, as `displaylist.js` takes it).
 *
 * Each image is served by its content: `<prefix><sha-256>.png`, the same address for the same
 * pixels whichever id or frame sent them, so a player's HTTP cache can keep it for good. An image
 * no id refers to any more stays servable for a while ([orphans] of them), for a player still
 * fetching what an earlier document named.
 */
class DisplayListImages(private val prefix: String, private val orphans: Int = 64) {
  private class Entry(val sha: String, val width: Int, val height: Int)

  private val byId = HashMap<String, Entry>()
  private val pngs = HashMap<String, ByteArray>()
  private val refs = HashMap<String, Int>()
  // Images no id refers to, oldest first.
  private val orphaned = LinkedHashSet<String>()
  private var pendingDrops: List<String> = emptyList()

  /** Takes in [frame]'s images and drops, before it is turned into a document. */
  @Synchronized
  fun take(frame: JsonObject) {
    pendingDrops.forEach(::forget)
    frame["images"]?.jsonObject?.forEach { (id, value) ->
      val image = value.jsonObject
      val png = Base64.getDecoder().decode(image.getValue("png").jsonPrimitive.content)
      val sha = sha256(png)
      forget(id)
      pngs.putIfAbsent(sha, png)
      refs[sha] = (refs[sha] ?: 0) + 1
      orphaned.remove(sha)
      byId[id] =
        Entry(
          sha,
          image["width"]?.jsonPrimitive?.int ?: 0,
          image["height"]?.jsonPrimitive?.int ?: 0,
        )
    }
    pendingDrops = frame["dropped"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
    frame["fonts"]?.jsonObject?.forEach { (digest, value) ->
      fonts.getOrPut(digest) { Base64.getDecoder().decode(value.jsonPrimitive.content) }
    }
  }

  /**
   * The app's own fonts its frames sent (`fonts`), by the digest their text names them with. Kept
   * through a [restart]: a digest names the same file for good.
   */
  private val fonts = HashMap<String, ByteArray>()

  /** The font file a frame's text names [digest], or null when no frame sent it. */
  @Synchronized fun font(digest: String): ByteArray? = fonts[digest]

  /**
   * Forgets every id, before a frame that starts its display's images anew (`reset`): their images
   * stay servable as [orphans] while a player may still fetch them, and the frame's own images take
   * back what they share.
   */
  @Synchronized
  fun restart() {
    pendingDrops = emptyList()
    byId.keys.toList().forEach(::forget)
  }

  /** The image a frame names [id], or null when no frame sent it. */
  @Synchronized
  fun image(id: String): RcImage? =
    byId[id]?.let { RcImage("$prefix${it.sha}.png", it.width, it.height) }

  /** Every image servable, by its SHA-256. */
  @Synchronized fun all(): Map<String, ByteArray> = HashMap(pngs)

  /** The PNG served as [sha], or null. */
  @Synchronized fun png(sha: String): ByteArray? = pngs[sha]

  private fun forget(id: String) {
    val entry = byId.remove(id) ?: return
    val left = (refs[entry.sha] ?: 1) - 1
    if (left > 0) {
      refs[entry.sha] = left
      return
    }
    refs.remove(entry.sha)
    orphaned.add(entry.sha)
    while (orphaned.size > orphans) {
      val oldest = orphaned.first()
      orphaned.remove(oldest)
      pngs.remove(oldest)
    }
  }

  companion object {
    /**
     * [frame], one with every image it draws in it (`displayList` with `whole`), as a document that
     * carries them too: a capture that draws without the service.
     */
    fun embedded(frame: JsonObject): ByteArray {
      val images =
        frame["images"]?.jsonObject.orEmpty().mapValues { (_, value) ->
          val image = value.jsonObject
          RcImage(
            "",
            image["width"]?.jsonPrimitive?.int ?: 0,
            image["height"]?.jsonPrimitive?.int ?: 0,
            Base64.getDecoder().decode(image.getValue("png").jsonPrimitive.content),
          )
        }
      val fonts =
        frame["fonts"]?.jsonObject.orEmpty().mapValues { (_, value) ->
          Base64.getDecoder().decode(value.jsonPrimitive.content)
        }
      return DisplayListRc({ images[it] }, { fonts[it] }).document(frame)
    }

    fun sha256(bytes: ByteArray): String =
      MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
  }
}
