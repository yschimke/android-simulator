package ee.schimke.composeai.simulator.filament

import ee.schimke.composeai.simulator.body.Bodies
import ee.schimke.composeai.simulator.body.DeviceScene
import ee.schimke.composeai.simulator.body.Orbit
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * `renderBodies`: every body in the table, three-quarters on and square on, as PNGs in the
 * directory named by the first argument, each with a test pattern on its screen (a gradient, with
 * the top left corner marked), so a body's look and its screen's orientation can be checked by eye.
 * Needs filament-jni on `java.library.path` (`-PfilamentJniDir`).
 */
fun main(args: Array<String>) {
  // Filament attaches a thread of its own that outlives a failure: exit either way.
  val ok = runCatching { renderAll(args) }.onFailure { it.printStackTrace() }.isSuccess
  kotlin.system.exitProcess(if (ok) 0 else 1)
}

private fun renderAll(args: Array<String>) {
  val out = File(args.firstOrNull() ?: "build/device-bodies").apply { mkdirs() }
  val only = args.getOrNull(1)?.takeIf { it.isNotEmpty() }
  FilamentDeviceRenderer().use { renderer ->
    for (body in
      Bodies.all().filter { only == null || it.name.contains(only, ignoreCase = true) }) {
      val (w, h) = body.screenPx
      val pattern = pattern(w, h)
      for ((label, orbit) in listOf("34" to Orbit(), "front" to Orbit.FRONT)) {
        val image = renderer.render(DeviceScene(body, orbit), pattern, 1L, 800, 800, Color.WHITE)
        val file =
          File(out, "${body.name.lowercase().replace(Regex("[^a-z0-9]+"), "-")}-$label.png")
        ImageIO.write(image, "png", file)
        println(file)
      }
    }
  }
}

private fun pattern(width: Int, height: Int): BufferedImage {
  val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
  val g = image.createGraphics()
  g.paint = GradientPaint(0f, 0f, Color(0x1a73e8), 0f, height.toFloat(), Color(0xfbbc04))
  g.fillRect(0, 0, width, height)
  g.color = Color(0xd93025)
  g.fillRect(0, 0, width / 4, height / 8)
  // An arrow pointing up, in shapes alone (no fonts): the frame's top.
  g.color = Color.WHITE
  val cx = width / 2
  g.fillPolygon(
    intArrayOf(cx, cx + width / 6, cx - width / 6),
    intArrayOf(height / 10, height / 4, height / 4),
    3,
  )
  g.fillRect(cx - width / 20, height / 4, width / 10, height / 6)
  g.dispose()
  return image
}
