package ee.schimke.composeai.cli.simulator.desktop

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.Window
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.JDialog
import javax.swing.RootPaneContainer
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The desktop shell's windows as they draw: the device window with an app's frame, the desk clock
 * with a watch face, and the logcat window with entries of each level, each painted into a PNG in
 * `desktop.previews.out` with an `index.json` naming them, for the PR before/after comment
 * (`.github/workflows/web-preview.yml`).
 *
 * The windows are the real ones, fed as the simulator feeds them (frames through the shared frame
 * file, logcat through `dump`), so it needs a display: `xvfb-run ./gradlew
 * :simulator-cli:desktopPreviews`. Each window is painted from its own components, without the
 * host's title bar, so the same code draws the same pixels on any display.
 */
class DesktopPreviewShots {
  private data class Shot(val id: String, val title: String)

  private val dir = Files.createTempDirectory("desktop-previews").toFile().apply { deleteOnExit() }
  private val shots = mutableListOf<Shot>()

  @Test
  fun `paint the windows`() {
    check(!GraphicsEnvironment.isHeadless()) {
      "needs a display: run as xvfb-run ./gradlew :simulator-cli:desktopPreviews"
    }
    val out =
      File(
        System.getProperty("desktop.previews.out")
          ?: error("run as :simulator-cli:desktopPreviews"),
      )
    out.deleteRecursively()
    out.mkdirs()

    val phoneFrames = File(dir, "phone").also { writeFrame(it, phoneScreen()) }
    val phone = DesktopWindow(phoneFrames, "Demo", 360, 640, Input)
    phone.show()
    awaitPainted { phone.stats()["framesPainted"] as Long > 0 }
    paint(phone.frame, File(out, "desktop-device.png"))
    shots += Shot("desktop-device", "Desktop: the device window, an app running")

    val logcat = LogcatWindow(phone.frame, Input::logcat)
    logcat.toggle()
    val dialog = awaitWindow { it is JDialog && it.title == "Logcat" && it.isShowing }
    awaitPainted { (dialog as JDialog).contentPane.componentCount > 0 }
    Thread.sleep(800) // its first ask, answered off the EDT
    paint(dialog, File(out, "desktop-logcat.png"))
    shots += Shot("desktop-logcat", "Desktop: the logcat window, every level")
    logcat.close()

    // The 3D view, where Filament can start here (EGL and filament-jni); skipped, with a note,
    // where it cannot.
    val started = java.util.concurrent.CompletableFuture<Boolean>()
    phone.show3d(true) { started.complete(it) }
    if (started.get(120, java.util.concurrent.TimeUnit.SECONDS)) {
      awaitPainted(timeoutMs = 60_000) { phone.picture3d() != null }
      paint(phone.frame, File(out, "desktop-device-3d.png"))
      shots += Shot("desktop-device-3d", "Desktop: the 3D device view, three-quarters on")
      phone.show3d(false)
    } else {
      System.err.println("desktop previews: no 3D view here; skipping its shot")
    }
    phone.close()

    val watchFrames = File(dir, "watch").also { writeFrame(it, watchFace()) }
    val clock =
      DeskClockWindow(
        watchFrames,
        "Desk clock",
        227,
        Input,
        ambientAfterS = 0,
        alwaysOnTop = false,
        idle = { null },
        shape = "square",
      )
    clock.show()
    awaitPainted { clock.stats()["framesPainted"] as Long > 0 }
    paint(clock.frame, File(out, "desktop-desk-clock.png"))
    shots += Shot("desktop-desk-clock", "Desktop: the desk clock, a watch face")
    clock.close()

    File(out, "index.json")
      .writeText(
        shots.joinToString(",\n", "[\n", "\n]\n") {
          """  {"id": "${it.id}", "title": "${it.title}"}"""
        },
      )
  }

  /** [window]'s contents, without the host's decorations, as a PNG. */
  private fun paint(window: Window, file: File) {
    var image: BufferedImage? = null
    SwingUtilities.invokeAndWait {
      val root: Component = (window as RootPaneContainer).rootPane
      root.validate()
      image =
        BufferedImage(root.width * SCALE, root.height * SCALE, BufferedImage.TYPE_INT_RGB).also {
          val g = it.createGraphics()
          // Twice the window's size, as a high-density screen draws it, for a sharp review.
          g.scale(SCALE.toDouble(), SCALE.toDouble())
          g.setRenderingHint(
            RenderingHints.KEY_INTERPOLATION,
            RenderingHints.VALUE_INTERPOLATION_BILINEAR,
          )
          root.paint(g)
          g.dispose()
        }
    }
    ImageIO.write(image!!, "png", file)
  }

  private fun awaitPainted(timeoutMs: Long = 15_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
      check(System.currentTimeMillis() < deadline) { "never painted" }
      Thread.sleep(50)
    }
    // Whatever the last frame queued on the EDT, done.
    SwingUtilities.invokeAndWait {}
  }

  private fun awaitWindow(match: (Window) -> Boolean): Window {
    val deadline = System.currentTimeMillis() + 15_000
    while (true) {
      Window.getWindows().firstOrNull(match)?.let {
        return it
      }
      check(System.currentTimeMillis() < deadline) { "the window never showed" }
      Thread.sleep(50)
    }
  }

  /** One frame of [image] in the file the simulator shares with the shell, as FrameStream does. */
  private fun writeFrame(file: File, image: BufferedImage) {
    val (w, h) = image.width to image.height
    RandomAccessFile(file, "rw").use { raf ->
      val size = FrameReader.HEADER + w * h * 4L
      raf.setLength(size)
      val map = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, size)
      map.order(ByteOrder.LITTLE_ENDIAN)
      map.putInt(0, FrameReader.MAGIC)
      map.putInt(4, 1)
      map.putInt(FrameReader.CAPACITY, w * h)
      map.putLong(FrameReader.SEQUENCE, 1)
      for (y in 0 until h) {
        for (x in 0 until w) {
          val rgb = image.getRGB(x, y)
          val i = FrameReader.HEADER + (y * w + x) * 4
          map.put(i, rgb.toByte()) // B
          map.put(i + 1, (rgb shr 8).toByte()) // G
          map.put(i + 2, (rgb shr 16).toByte()) // R
          map.put(i + 3, -1)
        }
      }
      map.putInt(FrameReader.WIDTH, w)
      map.putInt(FrameReader.HEIGHT, h)
      map.putLong(FrameReader.CAPTURED, 1)
      map.putInt(FrameReader.ORDER, FrameReader.BGRA)
      map.putInt(FrameReader.WRITE_MICROS, 120)
      map.putLong(FrameReader.FRAMES, 1)
      map.putLong(FrameReader.SEQUENCE, 2)
      map.force()
    }
  }

  private fun canvas(w: Int, h: Int, paint: (java.awt.Graphics2D) -> Unit): BufferedImage =
    BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also {
      val g = it.createGraphics()
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g.setRenderingHint(
        RenderingHints.KEY_TEXT_ANTIALIASING,
        RenderingHints.VALUE_TEXT_ANTIALIAS_ON,
      )
      paint(g)
      g.dispose()
    }

  private fun phoneScreen() =
    canvas(360, 640) { g ->
      g.color = Color(0xF7, 0xF2, 0xFA)
      g.fillRect(0, 0, 360, 640)
      g.color = ACCENT
      g.fillRect(0, 0, 360, 72)
      g.color = Color.WHITE
      g.font = Font(Font.SANS_SERIF, Font.BOLD, 22)
      g.drawString("Demo", 18, 46)
      g.font = Font(Font.SANS_SERIF, Font.PLAIN, 16)
      listOf("Buy milk", "Call the bank", "Book a table", "Water the plants").forEachIndexed { i, s
        ->
        val y = 88 + i * 72
        g.color = Color.WHITE
        g.fill(RoundRectangle2D.Double(16.0, y.toDouble(), 328.0, 60.0, 16.0, 16.0))
        g.color = Color(0x1D, 0x1B, 0x20)
        g.drawString(s, 32, y + 36)
      }
      g.color = ACCENT
      g.fill(Ellipse2D.Double(280.0, 556.0, 56.0, 56.0))
    }

  private fun watchFace() =
    canvas(454, 454) { g ->
      g.color = Color(0x10, 0x10, 0x14)
      g.fillRect(0, 0, 454, 454)
      g.color = ACCENT
      g.stroke = BasicStroke(14f)
      g.draw(Ellipse2D.Double(36.0, 36.0, 382.0, 382.0))
      g.color = Color.WHITE
      g.font = Font(Font.SANS_SERIF, Font.BOLD, 76)
      val text = "10:09"
      g.drawString(text, (454 - g.fontMetrics.stringWidth(text)) / 2, 250)
    }

  /** The simulator's side: input goes nowhere; logcat answers a few entries of each level. */
  private object Input : DesktopInput {
    override fun touch(action: String, x: Int, y: Int) {}

    override fun longPress(x: Int, y: Int) {}

    override fun scroll(x: Int, y: Int, vscroll: Double, hscroll: Double) {}

    override fun text(text: String) {}

    override fun key(key: KeyMapping.Key) {}

    override fun resize(widthDp: Int, heightDp: Int, dpi: Int) {}

    override fun focusGained() {}

    override fun closing() {}

    override fun logcat(since: Int, tail: Int?, generation: Int?): JsonObject = buildJsonObject {
      put("next", LOG.size)
      put("generation", 0)
      putJsonArray("entries") {
        if (since == 0) {
          LOG.forEach { (level, tag, message) ->
            addJsonObject {
              put("time", "01-01 10:09:00.000")
              put("level", level)
              put("tag", tag)
              put("message", message)
              put("pid", 4242)
            }
          }
        }
      }
    }
  }

  private companion object {
    const val SCALE = 2
    val ACCENT = Color(0x67, 0x50, 0xA4)
    val LOG =
      listOf(
        Triple("V", "Choreographer", "Frame time 16.6 ms"),
        Triple("D", "Demo", "Loaded 4 tasks"),
        Triple("I", "ActivityManager", "Displayed com.example.demo/.MainActivity"),
        Triple("W", "Demo", "Sync skipped: no network"),
        Triple("E", "Demo", "Could not reach the server"),
      )
  }
}
