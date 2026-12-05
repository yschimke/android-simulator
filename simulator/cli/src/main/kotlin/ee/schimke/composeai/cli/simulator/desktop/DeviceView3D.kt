package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.simulator.body.Bodies
import ee.schimke.composeai.simulator.body.Body
import ee.schimke.composeai.simulator.body.DeviceRenderer
import ee.schimke.composeai.simulator.body.DeviceScene
import ee.schimke.composeai.simulator.body.Display
import ee.schimke.composeai.simulator.body.FormFactor
import ee.schimke.composeai.simulator.body.Orbit
import java.awt.Color
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import javax.swing.SwingUtilities
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The desktop window's 3D view: the device's body in perspective ([DeviceScene]), with the app's
 * live frame on its screen, drawn by Filament ([FilamentDeviceView]) on a thread of its own and
 * shown by the Compose canvas in place of the flat frame. Dragging beside the body orbits it, the
 * wheel there zooms, and a press on the drawn screen is cast back onto the device ([devicePoint]),
 * so the app stays usable at any angle.
 *
 * The body is the table's for the frame's size when the table has one ([Bodies.forScreen]), or one
 * built round the screen; it follows the frame when the device rotates or resizes. A foldable
 * ([hinge]) is built round its own two screens ([Bodies.foldable]) and drawn at its hinge's angle,
 * turning as the simulator turns it, with the frame on the screen the device is using. As it shuts
 * the view turns round to its cover screen, on the back.
 */
internal class DeviceView3D(
  private val panelSize: () -> Dimension,
  private val onRedraw: () -> Unit,
  private val background: () -> Color = { Color.WHITE },
  /** Host pixels per window point. */
  private val scale: () -> Double,
  /**
   * The frame on the screen now, passed to the copier under the window's lock (the frame reader
   * recycles its images), with its version; null before the first.
   */
  private val frame: (copier: (BufferedImage) -> BufferedImage) -> Pair<BufferedImage, Long>?,
  private val notice: (String) -> Unit,
) {
  @Volatile
  var on = false
    private set

  @Volatile private var orbit = Orbit()
  @Volatile private var body: Body? = null
  private var bodyKey: Pair<Int, Int>? = null
  /** The scene and the size (host pixels) of the picture on show, for [devicePoint]. */
  @Volatile private var drawn: Drawn? = null
  @Volatile private var renderer: DeviceRenderer? = null
  private val signal = Object()
  private var dirty = false
  /**
   * Which run of the render loop is current: each [start] begins a new one, and a loop from an
   * earlier run (still finishing a picture when the view was turned off and on) stops at its next
   * look and never shows what it drew.
   */
  private var generation = 0
  /** Whether the view is wanted on: [stop] while the renderer is still loading cancels it. */
  @Volatile private var wanted = false

  /** The device's hinge, when it is a foldable; null otherwise. */
  @Volatile private var hinge: Hinge? = null

  /** The device's hinge as the simulator last reported it, or null for a device without one. */
  fun hinge(state: Hinge?) {
    hinge = state
    request()
  }

  private class Drawn(
    val scene: DeviceScene,
    val image: BufferedImage,
    val frameW: Int,
    val frameH: Int,
  )

  /**
   * Turns the view on. The renderer loads (filament-jni fetched on first use, Filament started) off
   * the event thread; [done] is called on the event thread with whether the view came on, after a
   * notice saying why when it did not.
   */
  fun start(done: (Boolean) -> Unit) {
    if (on) return done(true)
    wanted = true
    notice("Starting the 3D view…")
    Thread(
        {
          val loaded = FilamentDeviceView.renderer()
          SwingUtilities.invokeLater {
            val r = loaded.getOrElse {
              wanted = false
              notice("No 3D view: ${it.message ?: it.javaClass.simpleName}")
              return@invokeLater done(false)
            }
            // Turned off again while it loaded.
            if (!wanted) return@invokeLater done(false)
            renderer = r
            val run = synchronized(signal) { ++generation }
            on = true
            Thread({ loop(run) }, "desktop-3d").apply {
              isDaemon = true
              start()
            }
            request()
            notice("3D view: drag beside the device to turn it, scroll to zoom")
            done(true)
          }
        },
        "desktop-3d-load",
      )
      .apply {
        isDaemon = true
        start()
      }
  }

  fun stop() {
    wanted = false
    on = false
    drawn = null
    synchronized(signal) {
      generation++
      signal.notifyAll()
    }
    onRedraw()
  }

  private fun current(run: Int) = on && synchronized(signal) { run == generation }

  /** The picture to draw, at host pixels; null until the first is ready. */
  fun image(): BufferedImage? = drawn?.image

  /** Asks for a new picture: a frame came, the view resized or the camera moved. */
  fun request() {
    if (!on) return
    synchronized(signal) {
      dirty = true
      signal.notifyAll()
    }
  }

  fun turn(dxPoints: Int, dyPoints: Int) {
    orbit = orbit.turned(dxPoints * DEGREES_PER_POINT, dyPoints * DEGREES_PER_POINT)
    request()
  }

  fun zoom(notches: Double) {
    orbit = orbit.zoomed(Math.pow(ZOOM_PER_NOTCH, -notches).toFloat())
    request()
  }

  /** Back to three-quarters on, or square on to the screen with [front]. */
  fun reset(front: Boolean = false) {
    orbit = if (front) Orbit.FRONT else Orbit()
    request()
  }

  /**
   * The device pixel under the window point ([x], [y]), cast through the picture on show onto the
   * body's screen; null off the screen.
   */
  /**
   * Picture pixels per window point: the host's, but never under [MIN_RENDER_SCALE], so on a
   * low-density screen the picture is drawn larger and scaled down (supersampled), and the body's
   * edges and its screen's text stay sharp.
   */
  fun renderScale(): Double = max(scale(), MIN_RENDER_SCALE)

  fun devicePoint(x: Int, y: Int): Pair<Int, Int>? {
    val d = drawn ?: return null
    val s = renderScale()
    val (u, v) = d.scene.pick(x * s, y * s, d.image.width, d.image.height) ?: return null
    return (u * d.frameW).toInt().coerceIn(0, d.frameW - 1) to
      (v * d.frameH).toInt().coerceIn(0, d.frameH - 1)
  }

  fun describe(): Map<String, Any> =
    if (!on) mapOf("view" to "flat")
    else
      buildMap {
        put("view", "3d")
        put("orbit", mapOf("yaw" to orbit.yaw, "pitch" to orbit.pitch, "zoom" to orbit.zoom))
        body?.let {
          put("body", it.name)
          put("bodySource", it.note)
        }
        drawn?.let { d ->
          if (d.scene.body.fold != null) {
            put("hinge", d.scene.hingeDegrees)
            put("screen", d.scene.lit?.display?.name?.lowercase() ?: "none")
          }
        }
        renderer?.let { putAll(runCatching { it.describe() }.getOrDefault(emptyMap())) }
      }

  private fun loop(run: Int) {
    /** The frame the renderer reads, copied out of the window's recycled images; this run's own. */
    var copy: BufferedImage? = null
    fun copyOf(image: BufferedImage): BufferedImage =
      copyInto(
          copy?.takeIf {
            it.width == image.width && it.height == image.height && it.type == image.type
          },
          image,
        )
        .also { copy = it }
    while (current(run)) {
      val mine =
        synchronized(signal) {
          while (on && run == generation && !dirty) signal.wait()
          // A retired run leaves the flag alone: it may be the new run's first request.
          (run == generation).also { if (it) dirty = false }
        }
      if (!mine || !current(run)) break
      val s = renderScale()
      val size = panelSize()
      val width = (size.width * s).roundToInt()
      val height = (size.height * s).roundToInt()
      if (width <= 0 || height <= 0) continue
      val current = frame(::copyOf)
      val screen = current?.first
      val frameW = screen?.width ?: body?.screenPx?.first ?: DEFAULT_FRAME.first
      val frameH = screen?.height ?: body?.screenPx?.second ?: DEFAULT_FRAME.second
      val folding = hinge
      val now = System.nanoTime()
      val scene =
        if (folding != null) {
          val chosen = Bodies.foldable(folding.innerPx, folding.outerPx, folding.dpi)
          body = chosen
          // Not a body for this frame's size alone: a phone of the same size must not find it.
          bodyKey = null
          val angle = folding.angleAt(now)
          // The frame's size says which screen the device is on: the cover screen's, or the inner.
          val display = if (folding.isOuter(frameW, frameH)) Display.OUTER else Display.INNER
          DeviceScene(
            chosen,
            facing(orbit, angle),
            hingeDegrees = angle,
            quarterTurns = Bodies.quarterTurns(chosen, frameW, frameH, display),
            display = display,
          )
        } else {
          val chosen = bodyFor(frameW, frameH, scale())
          DeviceScene(chosen, orbit, quarterTurns = Bodies.quarterTurns(chosen, frameW, frameH))
        }
      val picture = runCatching {
        renderer!!.render(
          scene,
          screen,
          current?.second ?: -1L,
          width,
          height,
          background(),
        )
      }
        .getOrElse {
          if (current(run)) {
            notice("The 3D view stopped: ${it.message ?: it.javaClass.simpleName}")
            on = false
          }
          break
        }
      if (!current(run)) break
      drawn = Drawn(scene, picture, frameW, frameH)
      onRedraw()
      // While the hinge turns, the next picture is wanted at once.
      if (folding != null && folding.turning(now)) request()
    }
  }

  /**
   * [orbit] turned round as a foldable shuts: over the last [TURN_ROUND_FROM] degrees the view
   * swings to the back, where the cover screen is, and back again as it opens.
   */
  private fun facing(orbit: Orbit, angle: Float): Orbit {
    val t = ((TURN_ROUND_FROM - angle) / TURN_ROUND_FROM).coerceIn(0f, 1f)
    val swing = 180f * (0.5f - 0.5f * kotlin.math.cos(Math.PI.toFloat() * t))
    return if (swing == 0f) orbit else orbit.turned(swing, 0f)
  }

  private fun bodyFor(frameW: Int, frameH: Int, scale: Double): Body {
    val key = frameW to frameH
    body
      ?.takeIf { bodyKey == key }
      ?.let {
        return it
      }
    val dpi = (DesktopWindow.DEFAULT_DPI * scale).roundToInt()
    val smallestDp = min(frameW, frameH) / scale
    val formFactor = if (smallestDp >= TABLET_DP) FormFactor.TABLET else FormFactor.PHONE
    return Bodies.forScreen(frameW, frameH, dpi, formFactor).also {
      body = it
      bodyKey = key
    }
  }

  /** [image]'s pixels in [reuse] when given (the same size and type), else in a new image. */
  private fun copyInto(reuse: BufferedImage?, image: BufferedImage): BufferedImage {
    val target = reuse ?: BufferedImage(image.width, image.height, image.type)
    val from = image.raster.dataBuffer
    val to = target.raster.dataBuffer
    if (from is DataBufferInt && to is DataBufferInt) {
      System.arraycopy(from.data, 0, to.data, 0, min(from.data.size, to.data.size))
    } else {
      target.createGraphics().apply { drawImage(image, 0, 0, null) }.dispose()
    }
    return target
  }

  companion object {
    private const val DEGREES_PER_POINT = 0.4f
    /** Below this hinge angle, degrees, the view turns towards a foldable's cover screen. */
    private const val TURN_ROUND_FROM = 45f
    private const val MIN_RENDER_SCALE = 2.0
    private const val ZOOM_PER_NOTCH = 1.1
    /** A screen this many dp across its narrower side is a tablet's. */
    private const val TABLET_DP = 600
    /** A phone's screen, for a body before the first frame. */
    private val DEFAULT_FRAME = 1080 to 2400
  }
}

/**
 * A foldable's hinge as the simulator reports it (its `fold` event, or the `display` command's
 * `hinge`): the angle now, the device's two screens in pixels (natural orientation) and its
 * density, and, while it turns, from where to where over how long, from [startNanos].
 */
internal data class Hinge(
  val angle: Float,
  val innerPx: Pair<Int, Int>,
  val outerPx: Pair<Int, Int>,
  val dpi: Int,
  val from: Float? = null,
  val to: Float? = null,
  val durationMs: Long = 0,
  val startNanos: Long = 0,
) {
  /** The angle at [nanos] ([System.nanoTime]): along the turn, eased as the simulator eases it. */
  fun angleAt(nanos: Long): Float {
    if (from == null || to == null || durationMs <= 0) return angle
    val t = ((nanos - startNanos) / 1e6 / durationMs).toFloat().coerceIn(0f, 1f)
    val eased = (0.5 - 0.5 * kotlin.math.cos(Math.PI * t)).toFloat()
    return from + (to - from) * eased
  }

  fun turning(nanos: Long): Boolean =
    to != null && durationMs > 0 && nanos - startNanos < durationMs * 1_000_000L

  /** Whether a [w] by [h] frame is the cover screen's (either way round). */
  fun isOuter(w: Int, h: Int): Boolean {
    val (ow, oh) = outerPx
    fun near(a: Int, b: Int) = kotlin.math.abs(a - b) <= 2
    return (near(w, ow) && near(h, oh)) || (near(w, oh) && near(h, ow))
  }

  companion object {
    /**
     * The hinge in a `fold` event or `hinge` object, received at [nowNanos]; null for one with
     * `state` `none` or none at all.
     */
    fun parse(json: kotlinx.serialization.json.JsonObject?, nowNanos: Long): Hinge? {
      if (json == null) return null
      fun num(key: String) =
        (json[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()
      fun size(key: String, density: Double): Pair<Int, Int>? {
        val a = json[key] as? kotlinx.serialization.json.JsonArray ?: return null
        val w = a.getOrNull(0)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        val h = a.getOrNull(1)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        val wd = w?.toDoubleOrNull() ?: return null
        val hd = h?.toDoubleOrNull() ?: return null
        return Math.round(wd * density).toInt() to Math.round(hd * density).toInt()
      }
      val angle = num("angle") ?: return null
      val density = num("density") ?: return null
      val inner = size("innerDp", density) ?: return null
      val outer = size("outerDp", density) ?: return null
      val elapsed = num("elapsedMs")?.toLong() ?: 0L
      return Hinge(
        angle.toFloat(),
        inner,
        outer,
        Math.round(density * 160).toInt(),
        num("from")?.toFloat(),
        num("to")?.toFloat(),
        num("durationMs")?.toLong() ?: 0L,
        nowNanos - elapsed * 1_000_000L,
      )
    }
  }
}
