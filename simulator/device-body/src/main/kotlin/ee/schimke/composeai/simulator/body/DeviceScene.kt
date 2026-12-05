package ee.schimke.composeai.simulator.body

import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Where the 3D view's camera is: an orbit round the body's centre. [yaw] turns it round the body's
 * vertical axis (positive moves the camera to the body's right), [pitch] lifts it (positive looks
 * down on the body), both in degrees; [zoom] above 1 moves it closer. Yaw 0 and pitch 0 face the
 * screen square on.
 */
data class Orbit(
  val yaw: Float = DEFAULT_YAW,
  val pitch: Float = DEFAULT_PITCH,
  val zoom: Float = 1f,
) {

  /** This orbit turned by [dYaw] and [dPitch] degrees; pitch stops short of straight up or down. */
  fun turned(dYaw: Float, dPitch: Float): Orbit =
    copy(
      yaw = ((yaw + dYaw + 540f) % 360f) - 180f,
      pitch = (pitch + dPitch).coerceIn(-MAX_PITCH, MAX_PITCH),
    )

  /** This orbit [factor] times closer, within [MIN_ZOOM] and [MAX_ZOOM]. */
  fun zoomed(factor: Float): Orbit = copy(zoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM))

  companion object {
    /** Three-quarters on, as the figures on simee's demos page show a body. */
    const val DEFAULT_YAW = -28f
    const val DEFAULT_PITCH = 14f
    const val MAX_PITCH = 85f
    const val MIN_ZOOM = 0.4f
    const val MAX_ZOOM = 6f

    /** Square on to the screen. */
    val FRONT = Orbit(0f, 0f)

    /** Three-quarters on from behind: a foldable's cover screen, shut. */
    val BEHIND = Orbit().turned(180f, 0f)
  }
}

/** A camera in the body's frame (millimetres): where it is, what it looks at, and its field. */
data class SceneCamera(
  val eye: DoubleArray,
  val target: DoubleArray,
  val up: DoubleArray,
  /** The vertical field of view, in degrees. */
  val fovY: Double,
  val near: Double,
  val far: Double,
)

/**
 * What the 3D view shows: [body] seen from [orbit], a foldable opened to [hingeDegrees]. The camera
 * ([camera]) frames the whole body whatever the view's shape, and [pick] casts a point of the view
 * onto the screen in use ([lit]), so a press there is a touch on the device.
 *
 * Which screen shows the frame is [display]'s when given: the device's own, as the simulator
 * reports it, so a half-opened foldable shows the app on its bent inner screen. Without one, a
 * foldable's screens are in use only where a still picture of one reads clearly: the inner screen
 * open flat, the cover screen shut, neither part way.
 */
class DeviceScene(
  val body: Body,
  val orbit: Orbit = Orbit(),
  val hingeDegrees: Float = 180f,
  /**
   * Quarter turns the body is drawn at ([Bodies.quarterTurns]): 1 when the frame is landscape on a
   * screen whose row is portrait, or the other way round. The screen's (u, v) then shows the frame
   * at (v, 1 - u). The turn is counter-clockwise as the screen in use is seen ([turnSign]).
   */
  val quarterTurns: Int = 0,
  /** The screen the device shows its frame on ([Display.INNER], [Display.OUTER]); null to pose. */
  val display: Display? = null,
) {

  /** The screen showing the frame: [display]'s, the body's front screen, or a foldable's pose's. */
  val lit: Screen? = display?.let { body.screen(it) } ?: if (display == null) litScreen() else null

  /** Which way the screen in use faces once posed: true towards +z, the body's front. */
  private val litFacesFront: Boolean = lit?.let { facesFront(it) } ?: true

  /**
   * The quarter turn's direction about z: +1 counter-clockwise as seen from the front, -1 when the
   * screen in use faces the back, so it turns counter-clockwise as seen there.
   */
  val turnSign: Int
    get() = if (litFacesFront) 1 else -1

  /** The posed body's bounds (min x, y, z, max x, y, z), mm, before the quarter turn. */
  private val bounds: FloatArray = poseBounds()

  /** The camera for a view [width] by [height] pixels. */
  fun camera(width: Int, height: Int): SceneCamera {
    val aspect = width.toDouble() / max(1, height)
    val radius =
      0.5 *
        sqrt(
          (bounds[3] - bounds[0]).toDouble().sq() +
            (bounds[4] - bounds[1]).toDouble().sq() +
            (bounds[5] - bounds[2]).toDouble().sq(),
        )
    val center =
      doubleArrayOf(
        (bounds[0] + bounds[3]) / 2.0,
        (bounds[1] + bounds[4]) / 2.0,
        (bounds[2] + bounds[5]) / 2.0,
      )
    if (quarterTurns % 2 == 1) turn(center, turnSign)
    val halfY = Math.toRadians(FOV_Y / 2)
    // The bounding sphere fits the narrower of the two fields, with a margin.
    val halfFit = if (aspect >= 1) halfY else kotlin.math.atan(tan(halfY) * aspect)
    val distance = radius * MARGIN / sin(halfFit) / orbit.zoom
    val yaw = Math.toRadians(orbit.yaw.toDouble())
    val pitch = Math.toRadians(orbit.pitch.toDouble())
    val eye =
      doubleArrayOf(
        center[0] + distance * sin(yaw) * cos(pitch),
        center[1] + distance * sin(pitch),
        center[2] + distance * cos(yaw) * cos(pitch),
      )
    return SceneCamera(
      eye = eye,
      target = center,
      up = doubleArrayOf(0.0, 1.0, 0.0),
      fovY = FOV_Y,
      near = max(1.0, distance - radius * 2),
      far = distance + radius * 2,
    )
  }

  /**
   * Where the view's point ([x], [y] pixels from its top left, in a view [width] by [height]) falls
   * on the screen in use, as fractions of the frame from its top left (u right, v down); null off
   * the screen, when it faces away, or when no screen is in use.
   */
  fun pick(x: Double, y: Double, width: Int, height: Int): Pair<Double, Double>? {
    val screen = lit ?: return null
    val camera = camera(width, height)
    val eye = camera.eye.copyOf()
    val f = normalize(sub(camera.target, eye))
    val r = normalize(cross(f, camera.up))
    val u = cross(r, f)
    val t = tan(Math.toRadians(camera.fovY / 2))
    val aspect = width.toDouble() / max(1, height)
    val nx = (2 * (x + 0.5) / width - 1) * t * aspect
    val ny = (1 - 2 * (y + 0.5) / height) * t
    val dir =
      doubleArrayOf(
        f[0] + r[0] * nx + u[0] * ny,
        f[1] + r[1] * nx + u[1] * ny,
        f[2] + r[2] * nx + u[2] * ny,
      )
    if (quarterTurns % 2 == 1) {
      // Into the body's own frame: undo the quarter turn.
      turn(eye, -turnSign)
      turn(dir, -turnSign)
    }
    // A screen across the hinge (a foldable's inner one) is bent there: each half is on its own
    // panel, and the nearer hit wins.
    val panels = if (spansHinge(screen)) listOf(0, 1) else listOf(panelOf(screen))
    var best: Pair<Double, Pair<Double, Double>>? = null
    for (panel in panels) {
      val hit = pickOn(screen, panel, eye, dir) ?: continue
      if (best == null || hit.first < best.first) best = hit
    }
    val (fu, fv) = best?.second ?: return null
    return if (quarterTurns % 2 == 1) fv to 1 - fu else fu to fv
  }

  /**
   * Where the ray ([eye], [dir], in the body's frame) meets [screen]'s part on [panel]: its
   * distance along the ray and the screen's (u, v); null when it misses that part or meets its
   * back.
   */
  private fun pickOn(
    screen: Screen,
    panel: Int,
    eye: DoubleArray,
    dir: DoubleArray,
  ): Pair<Double, Pair<Double, Double>>? {
    val e = eye.copyOf()
    val d = dir.copyOf()
    // Into the panel as authored, flat: undo the hinge's turn of panel 1.
    if (panel == 1) {
      body.fold?.hinge?.transform(hingeDegrees)?.let { m ->
        unmove(e, m, true)
        unmove(d, m, false)
      }
    }
    val front = screen.face == Face.FRONT
    val z = if (front) body.depth / 2.0 else -body.depth / 2.0
    // The screen faces +z (front) or -z (back): a ray that reaches it travels into the face from
    // the side it faces.
    if (if (front) d[2] >= 0 || e[2] <= z else d[2] <= 0 || e[2] >= z) return null
    val s = (z - e[2]) / d[2]
    val px = e[0] + d[0] * s
    val py = e[1] + d[1] * s
    if (body.fold != null && body.panelAt(px.toFloat(), py.toFloat()) != panel) return null
    val (l, rt, bottom, top) = screen.rect()
    val across = (px - l) / (rt - l)
    // As the mesh's uvs run: a back screen reads upright from behind.
    val fu = if (front) across else 1 - across
    val fv = (top - py) / (top - bottom)
    if (fu !in 0.0..1.0 || fv !in 0.0..1.0) return null
    if (screen.shape == Shape.ROUND && (fu - 0.5).sq() + (fv - 0.5).sq() > 0.25) return null
    return s to (fu to fv)
  }

  /** Whether [screen] runs across a foldable's hinge, a half on each panel. */
  private fun spansHinge(screen: Screen): Boolean {
    val hinge = body.fold?.hinge ?: return false
    val (l, r, bottom, top) = screen.rect()
    return if (hinge.vertical) hinge.at in l..r else hinge.at in bottom..top
  }

  /** The panel [screen] is on; panel 0, which stays put, for one across the hinge. */
  private fun panelOf(screen: Screen): Int =
    if (spansHinge(screen)) 0 else body.panelAt(screen.centerX, screen.centerY)

  private fun litScreen(): Screen? {
    val fold = body.fold ?: return body.screens.firstOrNull { it.face == Face.FRONT }
    val hinge = fold.hinge
    val angle = hingeDegrees.coerceIn(hinge.min, hinge.max)
    return when {
      kotlin.math.abs(angle - HingeAxis.FLAT) <= HINGE_SLACK ->
        body.screens.firstOrNull { it.face == Face.FRONT }
      angle <= hinge.min + HINGE_SLACK -> body.screen(Display.OUTER)
      else -> null
    }
  }

  /** The hinge's transform of [screen]'s panel, when the screen is on panel 1 of a foldable. */
  private fun panelTransform(screen: Screen): FloatArray? {
    val fold = body.fold ?: return null
    if (panelOf(screen) != 1) return null
    return fold.hinge.transform(hingeDegrees)
  }

  private fun facesFront(screen: Screen): Boolean {
    val out = if (screen.face == Face.FRONT) 1f else -1f
    // The z of the face's normal once its panel is turned: column 2's z.
    val m = panelTransform(screen) ?: return out > 0
    return m[10] * out > 0
  }

  private fun poseBounds(): FloatArray {
    val b =
      floatArrayOf(
        Float.MAX_VALUE,
        Float.MAX_VALUE,
        Float.MAX_VALUE,
        -Float.MAX_VALUE,
        -Float.MAX_VALUE,
        -Float.MAX_VALUE,
      )
    val turnOne = body.fold?.hinge?.transform(hingeDegrees)
    val d = body.depth / 2f
    for ((i, p) in body.panels().withIndex()) {
      val m = if (i == 1) turnOne else null
      for (sx in listOf(-1f, 1f)) for (sy in listOf(-1f, 1f)) for (sz in listOf(-1f, 1f)) {
        val x = p.centerX + sx * p.width / 2f
        val y = p.centerY + sy * p.height / 2f
        val z = sz * d
        val q =
          if (m == null) floatArrayOf(x, y, z)
          else FloatArray(3) { k -> m[k] * x + m[4 + k] * y + m[8 + k] * z + m[12 + k] }
        for (k in 0..2) {
          b[k] = min(b[k], q[k])
          b[3 + k] = max(b[3 + k], q[k])
        }
      }
    }
    return b
  }

  companion object {
    /** A long lens's narrow field, so the body reads as a product shot, not a wide-angle selfie. */
    const val FOV_Y = 28.0
    private const val MARGIN = 1.08
    /** How near flat or shut, degrees, a foldable's hinge is still taken as flat or shut. */
    const val HINGE_SLACK = 1f

    private fun Double.sq() = this * this

    /** [a] turned a quarter about z, in place: counter-clockwise for [sign] 1, else clockwise. */
    private fun turn(a: DoubleArray, sign: Int) {
      val x = a[0]
      if (sign > 0) {
        a[0] = -a[1]
        a[1] = x
      } else {
        a[0] = a[1]
        a[1] = -x
      }
    }

    /** [a] taken back through the rigid column-major transform [m]: a point, or a direction. */
    private fun unmove(a: DoubleArray, m: FloatArray, point: Boolean) {
      val v =
        if (point) doubleArrayOf(a[0] - m[12], a[1] - m[13], a[2] - m[14])
        else doubleArrayOf(a[0], a[1], a[2])
      // The inverse of a rotation is its transpose: dot with each column.
      for (k in 0..2) a[k] = m[4 * k] * v[0] + m[4 * k + 1] * v[1] + m[4 * k + 2] * v[2]
    }

    private fun sub(a: DoubleArray, b: DoubleArray) =
      doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])

    private fun cross(a: DoubleArray, b: DoubleArray) =
      doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    private fun normalize(a: DoubleArray): DoubleArray {
      val l = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
      return doubleArrayOf(a[0] / l, a[1] / l, a[2] / l)
    }
  }
}

/**
 * Draws a [DeviceScene]: the body lit as a product shot, with the device's frame on its screen. The
 * desktop's renderer is Filament's (`:simulator-device-filament`), loaded apart from the CLI's own
 * classes; this contract is all the two share.
 */
interface DeviceRenderer : AutoCloseable {

  /**
   * [scene] drawn [width] by [height] pixels on [background], with [screen] on the body's screen
   * (black when null). [screenVersion] changes whenever [screen]'s pixels do, so an unchanged frame
   * is not uploaded again. Blocks until the picture is done.
   */
  fun render(
    scene: DeviceScene,
    screen: BufferedImage?,
    screenVersion: Long,
    width: Int,
    height: Int,
    background: Color,
  ): BufferedImage

  /** What the renderer draws with, for the `desktop` command's answer: its backend and so on. */
  fun describe(): Map<String, Any> = emptyMap()
}
