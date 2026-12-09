package ee.schimke.composeai.cli.simulator

import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The desktop's scale for Swing on Linux, where Java does not find a fractional one by itself.
 *
 * Java's X11 toolkit scales its windows by `GDK_SCALE` or GNOME's integer `scaling-factor` only. A
 * desktop at 125–175% (GNOME or KDE fractional scaling, XWayland apps scaling themselves) tells X11
 * apps through `Xft.dpi` instead, so the simulator's menus, toolbars and text came out at 100%:
 * tiny. When nothing has chosen a scale, this reads `Xft.dpi` and sets `sun.java2d.uiScale` before
 * the toolkit starts; the simulator JVMs inherit it ([ee.schimke.composeai.simulator.launch
 * .SimulatorJvm]). [ENV] overrides it (`1` turns it off).
 */
internal object HostUiScale {
  const val ENV: String = "ANDROID_SIMULATOR_UI_SCALE"
  const val PROPERTY: String = "sun.java2d.uiScale"
  private const val BASE_DPI = 96.0

  /** Sets [PROPERTY] for this JVM when [scale] finds one. Call before anything touches AWT. */
  fun apply() {
    runCatching { scale() }.getOrNull()?.let { System.setProperty(PROPERTY, it) }
  }

  /** The scale to set, or null to leave Java's own choice. */
  fun scale(
    osName: String = System.getProperty("os.name").orEmpty(),
    env: (String) -> String? = System::getenv,
    property: (String) -> String? = System::getProperty,
    xftDpi: () -> Double? = ::queryXftDpi,
  ): String? {
    if (!osName.startsWith("Linux")) return null
    env(ENV)
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?.let { chosen ->
        return chosen.toDoubleOrNull()?.takeIf { it in 0.5..4.0 }?.let(::format)
      }
    // Already chosen: by the user, or by the variables Java reads itself.
    if (!property(PROPERTY).isNullOrBlank()) return null
    if (!env("J2D_UISCALE").isNullOrBlank() || !env("GDK_SCALE").isNullOrBlank()) return null
    if (env("DISPLAY").isNullOrBlank()) return null
    val dpi = xftDpi() ?: return null
    return (dpi / BASE_DPI).takeIf { it > 1.0 && it <= 4.0 }?.let(::format)
  }

  /** Rounded to a quarter, as desktops offer: 1.25, 1.5, 1.75, 2. */
  private fun format(scale: Double): String {
    val quarters = (scale * 4).roundToInt() / 4.0
    return if (quarters == quarters.toInt().toDouble()) quarters.toInt().toString()
    else quarters.toString()
  }

  /** `Xft.dpi` from the X resource database, as `xrdb -query` prints it. */
  internal fun parseXftDpi(resources: String): Double? =
    resources
      .lineSequence()
      .map { it.trim() }
      .firstOrNull { it.startsWith("Xft.dpi:") }
      ?.substringAfter(':')
      ?.trim()
      ?.toDoubleOrNull()

  private fun queryXftDpi(): Double? {
    val process =
      runCatching { ProcessBuilder("xrdb", "-query").redirectErrorStream(true).start() }.getOrNull()
        ?: return null
    process.outputStream.close()
    if (!process.waitFor(2, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      return null
    }
    if (process.exitValue() != 0) return null
    return parseXftDpi(process.inputStream.bufferedReader().readText())
  }
}
