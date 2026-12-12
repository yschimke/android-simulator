package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.simulator.body.Bodies
import ee.schimke.composeai.simulator.body.Body
import ee.schimke.composeai.simulator.body.DeviceScene
import ee.schimke.composeai.simulator.body.Display
import ee.schimke.composeai.simulator.body.FormFactor
import ee.schimke.composeai.simulator.body.Orbit
import ee.schimke.composeai.simulator.body.Screen
import java.awt.BasicStroke
import java.awt.Color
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
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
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

    // `-Pdesktop.previews.extraScale=1.5`: the windows the host's fractional scale enlarges, as a
    // 150% Linux desktop shows them, under their own ids; the rest keep their own sizes.
    val extra = HostUiScale.extra
    val scaled = extra > 1.0
    val suffix = if (scaled) "-${(extra * 100).roundToInt()}pct" else ""
    val at = if (scaled) " at ${(extra * 100).roundToInt()}% (Linux)" else ""
    fun shot(id: String, title: String, window: Window) {
      paint(window, File(out, "$id$suffix.png"))
      shots += Shot("$id$suffix", "$title$at")
    }

    val phoneFrames = File(dir, "phone").also { writeFrame(it, phoneScreen()) }
    val phone = DesktopWindow(phoneFrames, "Demo", 360, 640, Input)
    phone.show()
    awaitPainted { phone.stats()["framesPainted"] as Long > 0 }
    shot("desktop-device", "Desktop: the device window, an app running", phone.frame)

    val logcat = LogcatWindow(phone.frame, Input::logcat)
    logcat.toggle()
    val dialog = awaitWindow { it is JDialog && it.title == "Logcat" && it.isShowing }
    awaitPainted { (dialog as JDialog).contentPane.componentCount > 0 }
    Thread.sleep(800) // its first ask, answered off the EDT
    shot("desktop-logcat", "Desktop: the logcat window, every level", dialog)
    logcat.close()

    // Location is featured, so it shows before the app asks for a fix; a service's panel the app
    // is not using waits behind "Show 1 more panel".
    val controls = ControlsWindow(phone.frame, set = { _, _, _ -> })
    controls.update(locationPanel())
    controls.update(unusedServicePanel())
    controls.toggle()
    val controlsDialog = awaitWindow { it is JDialog && it.title == "Controls" && it.isShowing }
    Thread.sleep(2_000) // the panel's document, written off the EDT
    awaitPainted { (controlsDialog as JDialog).contentPane.componentCount > 0 }
    shot(
      "desktop-controls",
      "Desktop: the controls window, a featured location panel and one more",
      controlsDialog,
    )
    controls.close()

    // `--host-approval ask`: the person's question, the first time the app connects to a host.
    val approvals =
      DesktopHostApprovals("ask", AwtDesktopHost({ phone.frame }, phone::notice), { "Demo" }, null)
    val asking =
      java.util.concurrent.CompletableFuture.supplyAsync {
        approvals.approvals.await("api.example.com", 443)
      }
    val question = awaitWindow { it is JDialog && it.title == "Network" && it.isShowing } as JDialog
    awaitPainted { question.contentPane.componentCount > 0 }
    paintSwing(question, File(out, "desktop-host-approval$suffix.png"))
    shots +=
      Shot(
        "desktop-host-approval$suffix",
        "Desktop: --host-approval ask, the app's first connection to a host$at",
      )
    // Answered (as the agent may), then the dialog closed: the answer stands.
    approvals.approvals.grant("api.example.com", by = "person")
    SwingUtilities.invokeAndWait { question.dispose() }
    check(asking.get(10, java.util.concurrent.TimeUnit.SECONDS))
    approvals.close()
    // `--host-approval agent`: the status line while the agent decides.
    phone.notice("Waiting for the agent to allow api.example.com")
    Thread.sleep(500)
    shot(
      "desktop-host-approval-agent",
      "Desktop: --host-approval agent, waiting for the agent's answer",
      phone.frame,
    )

    // The 3D view, where Filament can start here (EGL and filament-jni); skipped, with a note,
    // where it cannot.
    val started = java.util.concurrent.CompletableFuture<Boolean>()
    // Not at a fractional scale: the 3D view draws at the window's own pixels either way.
    if (scaled) started.complete(false) else phone.show3d(true) { started.complete(it) }
    if (started.get(120, java.util.concurrent.TimeUnit.SECONDS)) {
      awaitPainted(timeoutMs = 60_000) { phone.picture3d() != null }
      paint(phone.frame, File(out, "desktop-device-3d.png"))
      shots += Shot("desktop-device-3d", "Desktop: the 3D device view, three-quarters on")
      phone.show3d(false)
      bodies(out)
      turntable(out)
      folding(out)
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
    shot("desktop-desk-clock", "Desktop: the desk clock, a watch face", clock.frame)
    clock.close()

    writeIndex(out)
  }

  private fun writeIndex(out: File) {
    File(out, "index.json")
      .writeText(
        shots.joinToString(",\n", "[\n", "\n]\n") {
          """  {"id": "${it.id}", "title": "${it.title}"}"""
        },
      )
  }

  /**
   * The 3D view's bodies side by side, each with an app on its screen: a phone, a foldable open
   * flat and shut (its cover screen, from behind), a tablet, a round watch, a TV, a car's head unit
   * and a dual-screen device.
   */
  private fun bodies(out: File) {
    val renderer = FilamentDeviceView.renderer().getOrThrow()
    // At SCALE, as the windows are, for a sharp review: 400 by 444 points a body.
    val cell = 400 * SCALE
    val label = 44 * SCALE
    val sheet = BufferedImage(cell * 4, (cell + label) * 2, BufferedImage.TYPE_INT_RGB)
    val g = sheet.createGraphics()
    g.color = Color.WHITE
    g.fillRect(0, 0, sheet.width, sheet.height)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.font = Font(Font.SANS_SERIF, Font.PLAIN, 20 * SCALE)
    g.color = Color(0x44, 0x47, 0x4E)
    SHEET_BODIES.forEachIndexed { i, sheetBody ->
      val body = Bodies.named(sheetBody.body) ?: error("no body ${sheetBody.body}")
      val scene =
        if (sheetBody.shut) DeviceScene(body, Orbit.BEHIND, hingeDegrees = body.fold!!.hinge.min)
        else DeviceScene(body)
      val name = sheetBody.label
      val image =
        renderer.render(
          scene,
          screenFor(body, scene.lit),
          i + 1L,
          cell,
          cell,
          Color.WHITE,
        )
      val x = (i % 4) * cell
      val y = (i / 4) * (cell + label)
      g.drawImage(image, x, y, null)
      g.drawString(name, x + (cell - g.fontMetrics.stringWidth(name)) / 2, y + cell + 28 * SCALE)
    }
    g.dispose()
    ImageIO.write(sheet, "png", File(out, "desktop-device-bodies.png"))
    shots += Shot("desktop-device-bodies", "Desktop: the 3D view's device bodies")
  }

  /**
   * A foldable shut, its cover screen on, turning round, opening and turning a full circle, as an
   * animated GIF: what the 3D view's lighting and materials look like from every side. Its screens
   * are dark part way open, as a real one's are.
   */
  private fun turntable(out: File) {
    val renderer = FilamentDeviceView.renderer().getOrThrow()
    val body = Bodies.named(TURNTABLE_BODY) ?: error("no body $TURNTABLE_BODY")
    val hinge = body.fold!!.hinge
    val inner = screenFor(body)
    val cover = screenFor(body, body.screen(Display.OUTER))
    val scenes =
      // Shut, the cover screen towards the camera, then turned round to the front.
      List(4) { DeviceScene(body, Orbit.BEHIND, hingeDegrees = hinge.min) } +
        (1..12).map { i ->
          DeviceScene(body, Orbit.BEHIND.turned(15f * i, 0f), hingeDegrees = hinge.min)
        } +
        (1 until 16).map { i ->
          val t = (0.5 - 0.5 * kotlin.math.cos(Math.PI * i / 15)).toFloat()
          DeviceScene(body, Orbit(), hingeDegrees = hinge.min + (180f - hinge.min) * t)
        } +
        (0 until 36).map { i -> DeviceScene(body, Orbit(yaw = Orbit.DEFAULT_YAW + 10f * i)) }
    // The comment shows it 420 points wide: twice that less a little, for a high-density screen,
    // at a size a GIF of 67 frames keeps to. Each pose gets the frame its screen in use shows, at
    // that screen's own size.
    val frames = scenes.map {
      val screen = if (it.lit?.display == Display.OUTER) cover else inner
      renderer.render(it, screen, if (screen === cover) 2L else 1L, GIF_SIZE, GIF_SIZE, Color.WHITE)
    }
    AnimatedGif.write(frames, delayMs = 80, File(out, "desktop-device-turntable.gif"))
    shots +=
      Shot("desktop-device-turntable", "Desktop: the 3D view, a foldable opening and turning")
  }

  /**
   * The desktop window's 3D view of the `foldable` device as the simulator folds it: the real
   * window, fed the hinge as the simulator reports it and the frame of the screen the app is on
   * (the cover screen below 30 degrees), from shut to open flat and back, as an animated GIF. The
   * view turns round to the cover screen as it shuts.
   */
  private fun folding(out: File) {
    // The simulator's foldable presets at hdpi: 673x841 dp open, 411x891 dp shut.
    val inner = 1010 to 1262
    val outer = 617 to 1337
    val frames = File(dir, "foldable")
    writeFrame(frames, appScreen(outer.first, outer.second))
    val window = DesktopWindow(frames, "Foldable", GIF_SIZE / 2, GIF_SIZE / 2, Input)
    window.show()
    val started = java.util.concurrent.CompletableFuture<Boolean>()
    window.show3d(true) { started.complete(it) }
    check(started.get(120, java.util.concurrent.TimeUnit.SECONDS)) { "no 3D view" }
    val innerScreen = appScreen(inner.first, inner.second)
    val outerScreen = appScreen(outer.first, outer.second)
    var captured = 1L
    var onOuter = true
    val opening =
      (0..23).map { 180f * (0.5f - 0.5f * kotlin.math.cos(Math.PI.toFloat() * it / 23)) }
    val angles = List(4) { 0f } + opening + List(6) { 180f } + opening.reversed() + List(4) { 0f }
    val pictures = angles.map { angle ->
      val outerNow = angle < 30f
      if (outerNow != onOuter) {
        onOuter = outerNow
        writeFrame(frames, if (outerNow) outerScreen else innerScreen, ++captured)
      }
      window.hinge(Hinge(angle, inner, outer, 240))
      val screen = if (outerNow) "outer" else "inner"
      awaitPainted(timeoutMs = 60_000) {
        val d = window.describe()
        d["hinge"] == angle && d["screen"] == screen && window.picture3d() != null
      }
      copy(window.picture3d()!!)
    }
    window.close()
    AnimatedGif.write(pictures, delayMs = 60, File(out, "desktop-device-folding.gif"))
    shots +=
      Shot(
        "desktop-device-folding",
        "Desktop: the 3D view, the foldable device folding and opening",
      )
  }

  private fun copy(image: BufferedImage): BufferedImage =
    BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also {
      it.createGraphics().apply { drawImage(image, 0, 0, null) }.dispose()
    }

  /** The app laid out at a [w] by [h] pixel screen's own shape (its shorter side 360 dp). */
  private fun appScreen(w: Int, h: Int): BufferedImage {
    val dp = 360.0 / minOf(w, h)
    val source = phoneScreen((w * dp).toInt(), (h * dp).toInt(), extra = 1.0)
    return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also {
      val g = it.createGraphics()
      g.setRenderingHint(
        RenderingHints.KEY_INTERPOLATION,
        RenderingHints.VALUE_INTERPOLATION_BILINEAR,
      )
      g.drawImage(source, 0, 0, w, h, null)
      g.dispose()
    }
  }

  /**
   * What [body]'s [screen] (its front one by default) shows, at its pixels: the watch face on a
   * watch; elsewhere the app, laid out at the screen's own shape (its shorter side 360 dp), so
   * nothing is cropped or stretched: a foldable's cover screen gets a narrower layout than its
   * inner one.
   */
  private fun screenFor(body: Body, screen: Screen? = null): BufferedImage {
    val (w, h) = screen?.px ?: body.screenPx
    val source =
      if (body.formFactor == FormFactor.WATCH) watchFace()
      else {
        val dp = 360.0 / minOf(w, h)
        phoneScreen((w * dp).toInt(), (h * dp).toInt(), extra = 1.0)
      }
    return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also {
      val g = it.createGraphics()
      g.setRenderingHint(
        RenderingHints.KEY_INTERPOLATION,
        RenderingHints.VALUE_INTERPOLATION_BILINEAR,
      )
      g.drawImage(source, 0, 0, w, h, null)
      g.dispose()
    }
  }

  /** [window]'s contents, without the host's decorations, as a PNG. */
  /**
   * A plain Swing window (a dialog with no Compose in it), painted from its own components at the
   * scale it was laid out at, then enlarged: printed at twice its scale, a label's text no longer
   * fits the width its 1x metrics gave it.
   */
  private fun paintSwing(window: JDialog, file: File) {
    val image = onEdtShot {
      val pane = window.rootPane
      val actual = BufferedImage(pane.width, pane.height, BufferedImage.TYPE_INT_RGB)
      actual.createGraphics().also { pane.printAll(it) }.dispose()
      BufferedImage(pane.width * SCALE, pane.height * SCALE, BufferedImage.TYPE_INT_RGB).also {
        val g = it.createGraphics()
        g.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION,
          RenderingHints.VALUE_INTERPOLATION_BICUBIC,
        )
        g.drawImage(actual, 0, 0, it.width, it.height, null)
        g.dispose()
      }
    }
    ImageIO.write(image, "png", file)
  }

  private fun <T> onEdtShot(block: () -> T): T {
    var result: T? = null
    SwingUtilities.invokeAndWait { result = block() }
    @Suppress("UNCHECKED_CAST")
    return result as T
  }

  private fun paint(window: Window, file: File) {
    ImageIO.write(captureComposeWindow(window, SCALE), "png", file)
  }

  private fun awaitPainted(timeoutMs: Long = 15_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
      check(System.currentTimeMillis() < deadline) { "never painted" }
      Thread.sleep(50)
    }
    // Let Compose/Skiko flush the updated state to the SkiaLayer framebuffer.
    Thread.sleep(100)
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
  /** [image] as the simulator's frame file holds it: frame [captured] (1, 2, …) of [file]. */
  private fun writeFrame(file: File, image: BufferedImage, captured: Long = 1) {
    val (w, h) = image.width to image.height
    RandomAccessFile(file, "rw").use { raf ->
      // Never shorter: the window's reader may have the file mapped.
      val size = maxOf(FrameReader.HEADER + w * h * 4L, raf.length())
      raf.setLength(size)
      val map = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, size)
      map.order(ByteOrder.LITTLE_ENDIAN)
      map.putInt(0, FrameReader.MAGIC)
      map.putInt(4, 1)
      map.putInt(FrameReader.CAPACITY, ((size - FrameReader.HEADER) / 4).toInt())
      map.putLong(FrameReader.SEQUENCE, 2 * captured - 1)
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
      map.putLong(FrameReader.CAPTURED, captured)
      map.putInt(FrameReader.ORDER, FrameReader.BGRA)
      map.putInt(FrameReader.WRITE_MICROS, 120)
      map.putLong(FrameReader.FRAMES, captured)
      map.putLong(FrameReader.SEQUENCE, 2 * captured)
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

  /** A control panel as the simulator describes one: the device's location, in use. */
  private fun locationPanel(): JsonObject =
    kotlinx.serialization.json.Json.parseToJsonElement(
        """
        {"id":"location","title":"Location","order":0,"active":false,"featured":true,
         "controls":[
          {"key":"lat","label":"Latitude","type":"number","min":-90,"max":90,"step":0.0001},
          {"key":"lng","label":"Longitude","type":"number","min":-180,"max":180,"step":0.0001},
          {"key":"mock","label":"Mock location","type":"toggle"},
          {"key":"provider","label":"Provider","type":"choice","options":["gps","network"]}
         ],
         "values":{"lat":51.5072,"lng":-0.1276,"mock":true,"provider":"gps"}}
        """,
      )
      .let { it as JsonObject }

  private fun unusedServicePanel(): JsonObject =
    kotlinx.serialization.json.Json.parseToJsonElement(
        """
        {"id":"gms-pay","title":"Google Pay","order":60,"active":false,
         "controls":[{"key":"ready","label":"Ready to pay","type":"toggle"}],
         "values":{"ready":true}}
        """,
      )
      .let { it as JsonObject }

  /**
   * The demo app laid out [w] by [h] dp: an app bar, a list of tasks and a button. Drawn at the
   * window's [HostUiScale.extra] pixels a dp, as the device renders at the density it is given.
   */
  private fun phoneScreen(w: Int = 360, h: Int = 640, extra: Double = HostUiScale.extra) =
    canvas((w * extra).roundToInt(), (h * extra).roundToInt()) { g ->
      g.scale(extra, extra)
      g.color = Color(0xF7, 0xF2, 0xFA)
      g.fillRect(0, 0, w, h)
      g.color = ACCENT
      g.fillRect(0, 0, w, 72)
      g.color = Color.WHITE
      g.font = Font(Font.SANS_SERIF, Font.BOLD, 22)
      g.drawString("Demo", 18, 46)
      g.font = Font(Font.SANS_SERIF, Font.PLAIN, 16)
      listOf("Buy milk", "Call the bank", "Book a table", "Water the plants").forEachIndexed { i, s
        ->
        val y = 88 + i * 72
        g.color = Color.WHITE
        g.fill(RoundRectangle2D.Double(16.0, y.toDouble(), w - 32.0, 60.0, 16.0, 16.0))
        g.color = Color(0x1D, 0x1B, 0x20)
        g.drawString(s, 32, y + 36)
      }
      g.color = ACCENT
      g.fill(Ellipse2D.Double(w - 80.0, h - 84.0, 56.0, 56.0))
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

  private data class SheetBody(
    val body: String,
    val shut: Boolean = false,
    val label: String = body,
  )

  private companion object {
    const val SCALE = 2
    const val TURNTABLE_BODY = "Pixel 9 Pro Fold"
    const val GIF_SIZE = 720
    /** The contact sheet's bodies: open flat, or a foldable [shut] and seen from behind. */
    val SHEET_BODIES =
      listOf(
        SheetBody("Pixel 9"),
        SheetBody("Pixel 9 Pro Fold"),
        SheetBody("Pixel 9 Pro Fold", shut = true, label = "Pixel 9 Pro Fold (shut)"),
        SheetBody("Pixel Tablet"),
        SheetBody("Wear OS Large Round"),
        SheetBody("Television (1080p)"),
        SheetBody("Generic Android car (1024x768)"),
        SheetBody("Dual-screen (Surface Duo-style)"),
      )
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
