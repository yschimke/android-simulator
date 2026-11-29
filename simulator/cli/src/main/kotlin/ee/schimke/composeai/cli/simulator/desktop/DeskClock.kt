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
    /**
     * A Watch Face Format face's slots, in its XML's order, each with the desktop data that stands
     * in for the default provider it asks for ([standIn]): `weather`, `sun`, `battery`, or
     * [FACE_OWN] for a default the desktop has nothing for (the face keeps it), or null for a slot
     * with no default (the desktop's data may fill it). Empty when unknown (an androidx face).
     */
    val slotDefaults: List<String?> = emptyList(),
    /** The XML's `slotId` of each of [slotDefaults], in the same order. */
    val slotIds: List<Int> = emptyList(),
  )

  /** A slot whose own default provider the face keeps: the desktop has nothing like it. */
  const val FACE_OWN = "face"

  /**
   * The desktop data that stands in for a WFF slot's `DefaultProviderPolicy` (its primary,
   * secondary and system providers): the weather for a weather provider, the sun for a solar or
   * sunrise one, the battery for a battery one; [FACE_OWN] for anything else (steps, heart rate,
   * the next event, an alarm), which a desktop does not have.
   */
  fun standIn(policy: String): String {
    val p = policy.lowercase()
    return when {
      "solar" in p || "sunrise" in p || "sunset" in p -> "sun"
      "weather" in p -> "weather"
      "battery" in p -> "battery"
      else -> FACE_OWN
    }
  }

  /**
   * [xml]'s (a WFF `<WatchFace>` document) complication slots in order, each with its stand-in
   * ([standIn]), or null for a slot without a `DefaultProviderPolicy`.
   */
  fun slotDefaults(xml: String): List<String?> = slots(xml).map { it.second }

  /** [xml]'s complication slots in order: each `slotId` and its [slotDefaults] entry. */
  fun slots(xml: String): List<Pair<Int?, String?>> =
    Regex("""<ComplicationSlot\b(.*?)</ComplicationSlot>""", RegexOption.DOT_MATCHES_ALL)
      .findAll(xml)
      .map { slot ->
        Regex("""slotId="(\d+)"""").find(slot.groupValues[1])?.groupValues?.get(1)?.toIntOrNull() to
          Regex("""<DefaultProviderPolicy\b([^>]*)>""")
            .find(slot.groupValues[1])
            ?.groupValues
            ?.get(1)
            ?.takeIf { attrs ->
              // `EMPTY` (or no provider at all) is a default of nothing.
              Regex("""(primaryProvider|secondaryProvider)="[^"]+"""").containsMatchIn(attrs) ||
                Regex("""defaultSystemProvider="(?!EMPTY")[^"]+"""").containsMatchIn(attrs)
            }
            ?.let(::standIn)
      }
      .toList()

  /** A WFF APK's main watch face XML, when it is stored as text (as `res/raw` files are). */
  private fun watchFaceXml(apk: File): String? = runCatching {
    ZipFile(apk).use { zip ->
      val entry =
        zip.getEntry("res/raw/watchface.xml")
          ?: zip.entries().asSequence().firstOrNull {
            it.name.startsWith("res/raw/") && it.name.endsWith(".xml")
          }
          ?: return null
      val bytes = zip.getInputStream(entry).readBytes()
      bytes.toString(Charsets.UTF_8).takeIf { "<WatchFace" in it }
    }
  }
    .getOrNull()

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
    val face = of(signals, detected.isWffWatchFace) ?: return null
    if (face.kind != Kind.WFF) return face
    val slots = watchFaceXml(apk)?.let(::slots).orEmpty()
    return face.copy(
      slotDefaults = slots.map { it.second },
      slotIds = slots.map { it.first ?: -1 },
    )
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
