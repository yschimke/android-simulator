package ee.schimke.composeai.simulator.filament

import ee.schimke.composeai.simulator.body.Bodies
import ee.schimke.composeai.simulator.body.Body
import ee.schimke.composeai.simulator.body.DeviceScene
import ee.schimke.composeai.simulator.body.Orbit
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * `renderTurntable`: a body turning a full circle, as numbered PNG frames for a video (`ffmpeg -i
 * %03d.png`), in `<out>/<body>/`. A foldable opens from shut to flat first, its screens dark part
 * way. Arguments: the output directory, a body name filter, and optionally a PNG to show on the
 * screen (scaled to it; the test pattern otherwise). Needs filament-jni on `java.library.path`
 * (`-PfilamentJniDir`).
 */
fun main(args: Array<String>) {
  val ok = runCatching { renderTurntables(args) }.onFailure { it.printStackTrace() }.isSuccess
  kotlin.system.exitProcess(if (ok) 0 else 1)
}

private const val SIZE = 720
private const val TURN_FRAMES = 120
private const val HINGE_FRAMES = 60

private fun renderTurntables(args: Array<String>) {
  val out = File(args.getOrNull(0) ?: "build/turntables")
  val only = args.getOrNull(1)?.takeIf { it.isNotEmpty() }
  val screen = args.getOrNull(2)?.let { ImageIO.read(File(it)) }
  FilamentDeviceRenderer().use { renderer ->
    for (body in
      Bodies.all().filter { only == null || it.name.contains(only, ignoreCase = true) }) {
      val dir =
        File(out, slug(body)).apply {
          deleteRecursively()
          mkdirs()
        }
      // Each screen's picture at its own size: a foldable's cover screen is narrower.
      val pictures = HashMap<Pair<Int, Int>, BufferedImage>()
      var n = 0
      fun frame(scene: DeviceScene) {
        val (w, h) = scene.lit?.px ?: body.screenPx
        val picture =
          pictures.getOrPut(w to h) { screen?.let { fit(it, w, h) } ?: testPattern(w, h) }
        val image = renderer.render(scene, picture, (w * 31 + h).toLong(), SIZE, SIZE, Color.WHITE)
        ImageIO.write(image, "png", File(dir, "%03d.png".format(n++)))
      }
      body.fold?.hinge?.let { hinge ->
        // From shut (or as far as it closes) to flat: the cover screen on shut, the inner one flat.
        for (i in 0 until HINGE_FRAMES) {
          val t = ease(i / (HINGE_FRAMES - 1f))
          frame(DeviceScene(body, Orbit(), hingeDegrees = hinge.min + (180f - hinge.min) * t))
        }
      }
      for (i in 0 until TURN_FRAMES) {
        val a = 2 * PI * i / TURN_FRAMES
        // A full turn, bobbing gently so the top and the bottom show too.
        val orbit = Orbit(yaw = -28f + 360f * i / TURN_FRAMES, pitch = 14f + 10f * sin(a).toFloat())
        frame(DeviceScene(body, orbit))
      }
      println("$dir: $n frames")
    }
  }
}

private fun ease(t: Float) = (0.5 - 0.5 * cos(PI * t)).toFloat()

private fun slug(body: Body) = body.name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

/** [image] scaled to fill [w] by [h], cropped to its centre. */
private fun fit(image: BufferedImage, w: Int, h: Int): BufferedImage {
  val scale = maxOf(w.toDouble() / image.width, h.toDouble() / image.height)
  val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
  val g = out.createGraphics()
  g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
  val sw = (image.width * scale).toInt()
  val sh = (image.height * scale).toInt()
  g.drawImage(image, (w - sw) / 2, (h - sh) / 2, sw, sh, null)
  g.dispose()
  return out
}

private fun testPattern(w: Int, h: Int): BufferedImage =
  BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also {
    val g = it.createGraphics()
    g.paint = java.awt.GradientPaint(0f, 0f, Color(0x1a73e8), 0f, h.toFloat(), Color(0xfbbc04))
    g.fillRect(0, 0, w, h)
    g.dispose()
  }
