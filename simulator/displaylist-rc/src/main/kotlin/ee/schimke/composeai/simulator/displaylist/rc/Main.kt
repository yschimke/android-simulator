package ee.schimke.composeai.simulator.displaylist.rc

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Turns displaylist/1 frames, in order, into Remote Compose documents: `<frame>.json …` →
 * `<out>/<n>.rc`, and their images as `<out>/images/<sha-256>.png`, named in the documents as
 * `<prefix><sha-256>.png`.
 *
 *     Main <out> <prefix> <frame.json>…
 */
fun main(args: Array<String>) {
  require(args.size >= 3) { "usage: <out> <prefix>|--embed <frame.json>…" }
  val out = File(args[0]).apply { mkdirs() }
  if (args[1] == "--embed") {
    // Each frame on its own, every image it draws in it: documents that stand alone.
    args.drop(2).forEachIndexed { n, path ->
      val frame = Json.parseToJsonElement(File(path).readText()).jsonObject
      File(out, "$n.rc").writeBytes(DisplayListImages.embedded(frame))
    }
    return
  }
  val imagesDir = File(out, "images").apply { mkdirs() }
  val images = DisplayListImages(args[1])
  val rc = DisplayListRc(images::image, images::font)
  val written = HashSet<String>()
  args.drop(2).forEachIndexed { n, path ->
    val frame = Json.parseToJsonElement(File(path).readText()).jsonObject
    images.take(frame)
    File(out, "$n.rc").writeBytes(rc.document(frame))
    // Each frame's images as it is taken, before a later frame retires them for good.
    images.all().forEach { (sha, png) ->
      if (written.add(sha)) File(imagesDir, "$sha.png").writeBytes(png)
    }
  }
}
