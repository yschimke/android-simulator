package ee.schimke.composeai.simulator.body

import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.math.cos
import kotlin.math.max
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
 * onto the body's screen, so a press there is a touch on the device.
 */
class DeviceScene(
  val body: Body,
  val orbit: Orbit = Orbit(),
  val hingeDegrees: Float = 180f,
  /**
   * Quarter turns counter-clockwise about z the body is drawn at ([Bodies.quarterTurns]): 1 when
   * the frame is landscape on a body whose row is portrait, or the other way round. The screen's
   * (u, v) then shows the frame at (v, 1 - u).
   */
  val quarterTurns: Int = 0,
) {

  /** The camera for a view [width] by [height] pixels. */
  fun camera(width: Int, height: Int): SceneCamera {
    val aspect = width.toDouble() / max(1, height)
    val radius =
      0.5 *
        sqrt(body.width.toDouble().sq() + body.height.toDouble().sq() + body.depth.toDouble().sq())
    val halfY = Math.toRadians(FOV_Y / 2)
    // The bounding sphere fits the narrower of the two fields, with a margin.
    val halfFit = if (aspect >= 1) halfY else kotlin.math.atan(tan(halfY) * aspect)
    val distance = radius * MARGIN / sin(halfFit) / orbit.zoom
    val yaw = Math.toRadians(orbit.yaw.toDouble())
    val pitch = Math.toRadians(orbit.pitch.toDouble())
    val eye =
      doubleArrayOf(
        distance * sin(yaw) * cos(pitch),
        distance * sin(pitch),
        distance * cos(yaw) * cos(pitch),
      )
    return SceneCamera(
      eye = eye,
      target = doubleArrayOf(0.0, 0.0, 0.0),
      up = doubleArrayOf(0.0, 1.0, 0.0),
      fovY = FOV_Y,
      near = max(1.0, distance - radius * 2),
      far = distance + radius * 2,
    )
  }

  /**
   * Where the view's point ([x], [y] pixels from its top left, in a view [width] by [height]) falls
   * on the screen, as fractions of it from its top left (u right, v down); null off the screen or
   * when the screen faces away.
   */
  fun pick(x: Double, y: Double, width: Int, height: Int): Pair<Double, Double>? {
    val camera = camera(width, height)
    val eye = camera.eye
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
      // Into the body's own frame: the body turned +90° about z, so the ray turns -90°.
      unturn(eye)
      unturn(dir)
    }
    val screen = body.screen
    // The screen faces +z: a ray that reaches it travels towards -z from in front of it.
    if (dir[2] >= 0 || eye[2] <= screen.z) return null
    val s = (screen.z - eye[2]) / dir[2]
    val px = eye[0] + dir[0] * s
    val py = eye[1] + dir[1] * s
    val left = screen.centerX - screen.width / 2.0
    val top = screen.centerY + screen.height / 2.0
    val fu = (px - left) / screen.width
    val fv = (top - py) / screen.height
    if (fu !in 0.0..1.0 || fv !in 0.0..1.0) return null
    if (screen.round && (fu - 0.5).sq() + (fv - 0.5).sq() > 0.25) return null
    return if (quarterTurns % 2 == 1) fv to 1 - fu else fu to fv
  }

  companion object {
    /** A long lens's narrow field, so the body reads as a product shot, not a wide-angle selfie. */
    const val FOV_Y = 28.0
    private const val MARGIN = 1.08

    private fun Double.sq() = this * this

    /** [a] turned -90° about z, in place. */
    private fun unturn(a: DoubleArray) {
      val x = a[0]
      a[0] = a[1]
      a[1] = -x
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
