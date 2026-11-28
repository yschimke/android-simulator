package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.ManifestSignals
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.roundToInt

/**
 * A watch face on the desk: `android-simulator open <face.apk>`, or `--desk-clock`. The face alone,
 * in a round window of its own ([DeskClockWindow]), going to ambient when nobody looks at it, as a
 * watch does; or full screen as a screensaver; or as still frames for a widget ([StillWriter]).
 */
internal object DeskClock {

  /** What [read] found in an APK: a watch face, and the complication sources it brings. */
  data class Face(
    val kind: Kind,
    val packageName: String,
    /** The androidx (or legacy wearable) watch face service of a [Kind.SERVICE] face. */
    val service: String? = null,
    /** The APK's own `ComplicationDataSourceService`s, in manifest order. */
    val complicationSources: List<String> = emptyList(),
  )

  enum class Kind {
    /** A Watch Face Format (declarative, resource-only) face. */
    WFF,
    /** A watch face service: `androidx.wear.watchface.WatchFaceService` or the legacy library. */
    SERVICE,
  }

  const val WALLPAPER_ACTION = "android.service.wallpaper.WallpaperService"
  const val WATCH_FACE_CATEGORY = "com.google.android.wearable.watchface.category.WATCH_FACE"
  const val COMPLICATION_ACTION =
    "android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST"

  /** [apk]'s watch face, or null when it has none (an app, or a phone app). */
  fun read(apk: File): Face? {
    val detected = ApkFormFactor.inspect(apk)
    val signals =
      runCatching {
        ZipFile(apk).use { zip ->
          zip.getEntry("AndroidManifest.xml")?.let {
            ManifestSignals.read(zip.getInputStream(it).readBytes())
          }
        }
      }
        .getOrNull() ?: return null
    return of(signals, detected.isWffWatchFace)
  }

  /** The watch face [signals] declare: a WFF face when [wff], else its first face service. */
  fun of(signals: ManifestSignals, wff: Boolean): Face? {
    val sources =
      signals.components.filter { it.kind == "service" && COMPLICATION_ACTION in it.actions }
    if (wff) return Face(Kind.WFF, signals.packageName, null, sources.map { it.name })
    val service =
      signals.components.firstOrNull {
        it.kind == "service" &&
          WALLPAPER_ACTION in it.actions &&
          WATCH_FACE_CATEGORY in it.categories
      } ?: return null
    return Face(Kind.SERVICE, signals.packageName, service.name, sources.map { it.name })
  }

  /**
   * The simulator's options for [face] in [apk], before the user's own: a WFF APK is the launch
   * itself (the simulator hosts it), a service face is set as the watch face of its own APK.
   * `--no-theme-from-watchface`: there is no app to theme, and extracting the palette ran on every
   * frame.
   */
  fun launchArgs(apk: File, face: Face): List<String> =
    listOf(apk.path) +
      (if (face.kind == Kind.SERVICE) listOf("--watchface", face.service!!) else emptyList()) +
      listOf("--form-factor", "wear", "--no-theme-from-watchface")

  /** The window's sizes, in window points: the right-click menu's, and `--size`'s names. */
  val SIZES = linkedMapOf("small" to 160, "medium" to 240, "large" to 360, "huge" to 520)
  const val DEFAULT_SIZE = 240
  const val MIN_SIZE = 96
  const val MAX_SIZE = 1200

  /** `--size`: a name of [SIZES] or a number of points, clamped; null when it is neither. */
  fun size(value: String): Int? =
    SIZES[value.lowercase()] ?: value.toIntOrNull()?.coerceIn(MIN_SIZE, MAX_SIZE)

  /** A large round watch's display, Android Studio's `wearos_large_round`, in dp. */
  const val WATCH_DP = 227

  /**
   * The watch's display for a window [sizePt] points across on a screen of [scale]: a large round
   * watch's 227 dp, at the density that makes it one device pixel per screen pixel, so the face is
   * drawn at the window's own resolution (a face's layout is in dp, so it is the watch's either
   * way). Resizing later scales the frames instead: a watch face is made once for its display.
   */
  fun qualifiers(sizePt: Int, scale: Double): String {
    val pixels = sizePt * scale
    val dpi = (pixels * DesktopWindow.DEFAULT_DPI / WATCH_DP).roundToInt().coerceIn(120, 960)
    return "w${WATCH_DP}dp-h${WATCH_DP}dp-round-watch-${DesktopLaunch.densityQualifier(dpi)}"
  }

  /** The simulator's properties for a desk clock: slow frames while the face dozes. */
  fun properties(dozeFrameMs: Long): Map<String, String> =
    mapOf("composeai.simulator.dozeFrameMs" to dozeFrameMs.toString())

  /**
   * The simulator JVM's options for a desk clock, in place of [DesktopLaunch.JVM_OPTIONS]: a
   * periodic collection every 30 seconds rather than every second. An app at 70 frames a second
   * needed one a second to free its frames' native pixels; a face draws one frame a second, and the
   * collection each second was most of an idle desk clock's CPU (a concurrent cycle of about 140
   * ms: 14% of a core).
   */
  val JVM_OPTIONS = listOf("-XX:G1PeriodicGCInterval=30000")

  /** How often the simulator draws while the face is in ambient: once a second. */
  const val DOZE_FRAME_MS = 1_000L

  /** `--ambient-after`'s default: a watch's own screen timeout is about this. */
  const val DEFAULT_AMBIENT_AFTER_S = 15
}
