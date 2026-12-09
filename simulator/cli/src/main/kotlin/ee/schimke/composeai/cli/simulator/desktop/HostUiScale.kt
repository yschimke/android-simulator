package ee.schimke.composeai.cli.simulator.desktop

import java.awt.GraphicsEnvironment
import java.util.concurrent.TimeUnit
import javax.swing.UIManager
import javax.swing.plaf.FontUIResource
import kotlin.math.floor

/**
 * The host's UI scale where Java cannot apply all of it. On Linux, Java's X11 toolkit takes only a
 * whole-number scale (`sun.java2d.uiScale` is truncated to an int), so on a 125% or 150% desktop
 * every window draws at 100%: tiny menus and text. The desktop publishes its scale to X apps as
 * `Xft.dpi` (GNOME and KDE both do); from it, [configure] sets the whole number Java can use and
 * keeps the rest as [extra], which the windows apply themselves: Swing fonts ([scaleSwingFonts])
 * and Compose's density ([SimulatorDesktopTheme]). Both properties reach the simulator's JVM too,
 * whose `UiScale` does the same for the device window.
 *
 * Nothing changes when the user has chosen a scale already (`GDK_SCALE`, `J2D_UISCALE` or
 * `-Dsun.java2d.uiScale`), on another OS, or headless. `ANDROID_SIMULATOR_UI_SCALE` (a factor such
 * as `1.5`, or `1` for none) overrides what the desktop reports.
 */
internal object HostUiScale {
  const val UI_SCALE_PROPERTY = "sun.java2d.uiScale"
  /** Mirrors `UiScale.EXTRA_PROPERTY` in `:simulator-core`, which reads it in the device's JVM. */
  const val EXTRA_PROPERTY = "composeai.ui.extraScale"
  const val ENV_OVERRIDE = "ANDROID_SIMULATOR_UI_SCALE"
  private const val DEFAULT_XFT_DPI = 96.0
  private const val XRDB_TIMEOUT_MS = 1_500L

  @Volatile private var fontsScaled = false

  /** The part of the host's scale Compose and Swing apply themselves; 1 when there is none. */
  val extra: Double
    get() = parseExtra(System.getProperty(EXTRA_PROPERTY))

  /** Sets both properties from the desktop's scale. Before any AWT class loads: first in main. */
  fun configure(
    env: Map<String, String> = System.getenv(),
    os: String = System.getProperty("os.name").orEmpty(),
    xftDpi: () -> Double? = ::queryXftDpi,
  ) {
    if (System.getProperty("java.awt.headless") == "true") return
    val (whole, extra) = plan(env, os, System.getProperty(UI_SCALE_PROPERTY), xftDpi) ?: return
    System.setProperty(UI_SCALE_PROPERTY, whole.toString())
    if (extra > 1.0) System.setProperty(EXTRA_PROPERTY, "%.4f".format(java.util.Locale.ROOT, extra))
  }

  /**
   * The whole-number scale Java should use and the extra factor left over, or null to leave Java
   * alone. A [scale] of 1.5 is 1 and 1.5; 2.5 is 2 and 1.25; 2 is 2 and 1.
   */
  fun plan(
    env: Map<String, String>,
    os: String,
    uiScaleProperty: String?,
    xftDpi: () -> Double?,
  ): Pair<Int, Double>? {
    if (!os.startsWith("Linux")) return null
    val override = env[ENV_OVERRIDE]?.trim()?.toDoubleOrNull()
    val scale =
      when {
        override != null -> override
        uiScaleProperty != null || env["GDK_SCALE"] != null || env["J2D_UISCALE"] != null ->
          return null
        env["DISPLAY"].isNullOrEmpty() -> return null
        else -> xftDpi()?.let { it / DEFAULT_XFT_DPI } ?: return null
      }
    return split(scale)
  }

  /** [scale] as Java's whole number and the factor left over; null when it is no bigger than 1. */
  fun split(scale: Double): Pair<Int, Double>? {
    if (!(scale > 1.01) || scale > 8) return null
    val whole = floor(scale + 0.01).toInt().coerceAtLeast(1)
    val extra = scale / whole
    return whole to (if (extra < 1.01) 1.0 else extra)
  }

  fun parseExtra(value: String?): Double =
    value?.trim()?.toDoubleOrNull()?.takeIf { it in 1.0..4.0 } ?: 1.0

  /**
   * Multiplies the look and feel's default fonts (menus, labels, buttons) by [extra]. Once per JVM,
   * on the event thread before the first window; nothing headless or without an extra factor.
   */
  fun scaleSwingFonts() {
    if (fontsScaled) return
    fontsScaled = true
    val factor = extra
    if (factor <= 1.001 || GraphicsEnvironment.isHeadless()) return
    val keys = UIManager.getLookAndFeelDefaults().keys.toList()
    for (key in keys) {
      val font = UIManager.get(key) as? FontUIResource ?: continue
      UIManager.put(key, FontUIResource(font.deriveFont((font.size2D * factor).toFloat())))
    }
  }

  /** The desktop's `Xft.dpi` (`xrdb -query`); null when it publishes none or xrdb is missing. */
  private fun queryXftDpi(): Double? = runCatching {
    // Into a file, so a stalled X server (a stale DISPLAY) costs the timeout and no more: reading
    // the pipe would block until xrdb exits.
    val out = java.io.File.createTempFile("xrdb", ".txt")
    try {
      val process =
        ProcessBuilder("xrdb", "-query")
          .redirectError(ProcessBuilder.Redirect.DISCARD)
          .redirectOutput(out)
          .start()
      if (!process.waitFor(XRDB_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        process.destroyForcibly().waitFor(XRDB_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        null
      } else parseXftDpi(out.readText())
    } finally {
      out.delete()
    }
  }
    .getOrNull()

  fun parseXftDpi(resources: String): Double? =
    resources
      .lineSequence()
      .map { it.trim() }
      .firstOrNull { it.startsWith("Xft.dpi:") }
      ?.substringAfter(':')
      ?.trim()
      ?.toDoubleOrNull()
      ?.takeIf { it > 0 }
}
