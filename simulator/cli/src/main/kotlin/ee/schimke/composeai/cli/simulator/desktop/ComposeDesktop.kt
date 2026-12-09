package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.awt.image.BufferedImage
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.toBufferedImage

private val LightColors =
  lightColorScheme(
    primary = Color(0xFF6750A4),
    onPrimary = Color.White,
    surface = Color(0xFFFAFAFC),
    onSurface = Color(0xFF1D1B20),
    surfaceVariant = Color(0xFFEEEBF2),
    onSurfaceVariant = Color(0xFF49454F),
    outline = Color(0xFFC9C4D0),
  )

private val DarkColors =
  darkColorScheme(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF381E72),
    surface = Color(0xFF1C1B1F),
    onSurface = Color(0xFFE6E1E5),
    surfaceVariant = Color(0xFF2B2930),
    onSurfaceVariant = Color(0xFFCAC4D0),
    outline = Color(0xFF49454F),
  )

/**
 * Shared Material 3 theme for the Compose Multiplatform desktop windows. With [scaled], a dp is
 * [HostUiScale.extra] window points, so the window's text and controls take the host's whole scale,
 * fraction included; a window sized in points ([sizeComposeWindowContent]) agrees.
 */
@Composable
internal fun SimulatorDesktopTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  scaled: Boolean = true,
  content: @Composable () -> Unit,
) {
  val extra = if (scaled) HostUiScale.extra else 1.0
  val themed =
    @Composable {
      MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors, content = content)
    }
  if (extra == 1.0) return themed()
  val density = LocalDensity.current
  CompositionLocalProvider(
    LocalDensity provides Density(density.density * extra.toFloat(), density.fontScale),
    content = themed,
  )
}

/** Runs [body] synchronously on the AWT/Swing event dispatch thread. */
internal fun <T> onEdt(body: () -> T): T {
  if (SwingUtilities.isEventDispatchThread()) {
    // Every window is made here: its menus take the host's fractional scale.
    HostUiScale.scaleSwingFonts()
    return body()
  }
  var result: Result<T>? = null
  SwingUtilities.invokeAndWait {
    HostUiScale.scaleSwingFonts()
    result = runCatching(body)
  }
  return result!!.getOrThrow()
}

/** Finds the Skiko rendering layer inside a ComposeWindow or ComposeDialog. */
internal fun findSkiaLayer(component: Component): SkiaLayer? {
  if (component is SkiaLayer) return component
  if (component is Container) {
    for (child in component.components) {
      findSkiaLayer(child)?.let {
        return it
      }
    }
  }
  return null
}

/**
 * Captures [window]'s contents (its native menu bar if present plus its Compose SkiaLayer) as a
 * [BufferedImage] at [scale]x density, for visual verification in `DesktopPreviewShots`.
 */
internal fun captureComposeWindow(window: Window, scale: Int = 2): BufferedImage = onEdt {
  val layer = findSkiaLayer(window)
  val menuBar = (window as? JFrame)?.jMenuBar?.takeIf { it.isVisible && it.height > 0 }
  val menuH = menuBar?.height ?: 0
  val contentW = (layer?.width?.takeIf { it > 0 } ?: window.width).coerceAtLeast(1)
  val contentH = (layer?.height?.takeIf { it > 0 } ?: window.height).coerceAtLeast(1)
  // Copied while the bitmap is held: toBufferedImage wraps its native pixels, which go with it
  // once it is collected, and a later blit reads freed memory (a SIGSEGV in DirectDataBuffer).
  val shot =
    layer?.screenshot()?.let { bitmap ->
      try {
        val wrapped = bitmap.toBufferedImage()
        BufferedImage(wrapped.width, wrapped.height, BufferedImage.TYPE_INT_ARGB).also {
          val g = it.createGraphics()
          g.drawImage(wrapped, 0, 0, null)
          g.dispose()
        }
      } finally {
        java.lang.ref.Reference.reachabilityFence(bitmap)
        bitmap.close()
      }
    }
  val outW = contentW * scale
  val outH = (menuH + contentH) * scale
  BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB).also { out ->
    val g = out.createGraphics()
    g.color = java.awt.Color.WHITE
    g.fillRect(0, 0, outW, outH)
    g.setRenderingHint(
      java.awt.RenderingHints.KEY_INTERPOLATION,
      java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR,
    )
    if (menuBar != null && menuH > 0) {
      val mg = g.create() as java.awt.Graphics2D
      mg.scale(scale.toDouble(), scale.toDouble())
      menuBar.paint(mg)
      mg.dispose()
    }
    if (shot != null) {
      g.drawImage(shot, 0, menuH * scale, contentW * scale, contentH * scale, null)
    }
    g.dispose()
  }
}

/**
 * Sizes a [ComposeWindow] so its Compose content area is [contentWidthDp] by [contentHeightDp],
 * accounting for window insets and any visible menu bar.
 */
internal fun sizeComposeWindowContent(
  frame: androidx.compose.ui.awt.ComposeWindow,
  contentWidthDp: Int,
  contentHeightDp: Int,
  extra: Double = HostUiScale.extra,
) {
  frame.pack()
  val insets = frame.insets
  val menuH = frame.jMenuBar?.takeIf { it.isVisible }?.preferredSize?.height ?: 0
  frame.setSize(
    (contentWidthDp * extra).roundToInt() + insets.left + insets.right,
    (contentHeightDp * extra).roundToInt() + insets.top + insets.bottom + menuH,
  )
}

/** The screen area [window] (or else the default screen) can use: less its panels and dock. */
internal fun usableScreen(window: Window?): java.awt.Rectangle? {
  val config =
    window?.graphicsConfiguration
      ?: runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
          .defaultScreenDevice
          .defaultConfiguration
      }
        .getOrNull()
      ?: return null
  val bounds = config.bounds
  val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
  return java.awt.Rectangle(
    bounds.x + insets.left,
    bounds.y + insets.top,
    bounds.width - insets.left - insets.right,
    bounds.height - insets.top - insets.bottom,
  )
}

/** [size] no bigger than [area], when there is one. */
internal fun cappedTo(size: java.awt.Dimension, area: java.awt.Rectangle?): java.awt.Dimension =
  if (area == null) size
  else java.awt.Dimension(minOf(size.width, area.width), minOf(size.height, area.height))

/** A window [widthDp] x [heightDp] dp across, in window points: [HostUiScale.extra] a dp. */
internal fun scaledSize(widthDp: Int, heightDp: Int, extra: Double = HostUiScale.extra) =
  java.awt.Dimension((widthDp * extra).roundToInt(), (heightDp * extra).roundToInt())
