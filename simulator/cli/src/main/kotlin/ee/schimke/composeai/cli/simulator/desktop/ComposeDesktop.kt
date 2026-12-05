package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.awt.image.BufferedImage
import javax.swing.JFrame
import javax.swing.SwingUtilities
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

/** Shared Material 3 theme for the Compose Multiplatform desktop windows. */
@Composable
internal fun SimulatorDesktopTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  content: @Composable () -> Unit,
) {
  MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors, content = content)
}

/** Runs [body] synchronously on the AWT/Swing event dispatch thread. */
internal fun <T> onEdt(body: () -> T): T {
  if (SwingUtilities.isEventDispatchThread()) return body()
  var result: Result<T>? = null
  SwingUtilities.invokeAndWait { result = runCatching(body) }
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
  val shot = layer?.screenshot()?.toBufferedImage()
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
) {
  frame.pack()
  val insets = frame.insets
  val menuH = frame.jMenuBar?.takeIf { it.isVisible }?.preferredSize?.height ?: 0
  frame.setSize(
    contentWidthDp + insets.left + insets.right,
    contentHeightDp + insets.top + insets.bottom + menuH,
  )
}
