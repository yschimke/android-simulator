package ee.schimke.composeai.cli.simulator.desktop

import java.awt.GraphicsEnvironment
import java.io.File
import kotlin.math.roundToInt

/** What `android-simulator --desktop` sets up before the simulator starts. */
internal object DesktopLaunch {

  /**
   * The window's first size, in dp (window points): a phone's proportions, short enough for a
   * laptop.
   */
  const val WIDTH_DP = 412
  const val HEIGHT_DP = 732

  /**
   * The simulator JVM's options for a desktop app, before the user's own. Each frame Robolectric
   * draws and captures is a bitmap whose native pixels are freed only when the GC runs, and a
   * device's GC runs on native allocation pressure, which Robolectric's does not: at 70 frames a
   * second the app held 2.7 GB of them between the simulator's usual collections (every 5 s). Every
   * second keeps it under 1 GB, for a few milliseconds of collection.
   */
  val JVM_OPTIONS = listOf("-XX:G1PeriodicGCInterval=1000")

  /** `--links`: what an http(s) link the app opens does. */
  val LINK_POLICIES = listOf("ask", "open", "block")

  /** The default screen's scale factor: 2 on a Retina or 200% display; 1 without a screen. */
  fun hostScale(): Double =
    runCatching {
      GraphicsEnvironment.getLocalGraphicsEnvironment()
        .defaultScreenDevice
        .defaultConfiguration
        .defaultTransform
        .scaleX
    }
      .getOrNull()
      ?.takeIf { it > 0 } ?: 1.0

  /** The density the device takes on a screen of [scale]: a dp is one window point. */
  fun dpi(scale: Double): Int = (DesktopWindow.DEFAULT_DPI * scale).roundToInt()

  /** A density qualifier: the bucket's name when it is one, else `<n>dpi`. */
  fun densityQualifier(dpi: Int): String =
    when (dpi) {
      120 -> "ldpi"
      160 -> "mdpi"
      213 -> "tvdpi"
      240 -> "hdpi"
      320 -> "xhdpi"
      480 -> "xxhdpi"
      640 -> "xxxhdpi"
      else -> "${dpi}dpi"
    }

  /** The device's display at launch: the window's first size at the screen's density. */
  fun qualifiers(scale: Double): String =
    "w${WIDTH_DP}dp-h${HEIGHT_DP}dp-${densityQualifier(dpi(scale))}"

  /**
   * The simulator JVM's properties: Robolectric hands each frame it captures to `FrameStream`,
   * which writes them into [frames]; `composeai.simulator.desktop` turns on the events the shell
   * needs (the clipboard's).
   */
  fun properties(frames: File): Map<String, String> =
    mapOf(
      "robolectric.recordVideo" to "true",
      "robolectric.videoPath" to frames.absolutePath,
      "composeai.simulator.desktop" to "true",
    )
}
