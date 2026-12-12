package ee.schimke.composeai.simulator.sysui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import org.jetbrains.skia.Image

/**
 * Draws [StatusBarDocument] headless, as a screenshot composites it over an app's frame: one scene
 * kept for the device, its named values set before each frame. Not thread-safe; a host draws one
 * device's bar on one thread.
 */
class StatusBarRenderer(
  /** The bar's width in pixels: the device's screen. */
  val width: Int,
  /**
   * The bar's height in pixels: [StatusBarDocument.HEIGHT_DP], or a display cutout's when that is
   * taller. The bar's content keeps its size and is centred in it, as the app's bar is.
   */
  val height: Int,
  /** The device's density, as pixels per dp. */
  val density: Float,
  /**
   * The device's font scale (`statusBar` → `fontScale`): the clock and battery percentage are sized
   * in sp, as the app's bar sizes them.
   */
  val fontScale: Float = 1f,
  /**
   * Where the bar's content may go, in pixels across it: the document's own 16dp from each side, or
   * further in, clear of a display cutout, as the app's bar lays out (`statusBar` → `contentPx`).
   */
  val content: IntRange = Math.round(PAD_DP * density)..width - Math.round(PAD_DP * density),
) : AutoCloseable {

  private val named = mutableStateMapOf<String, RcNamedValue>()
  private val scene = ImageComposeScene(width, height, Density(density, fontScale))
  private var time = 0L

  init {
    val bytes = document
    scene.setContent {
      // The document pads its row by PAD_DP; a cutout moves the content further in.
      val start = (content.first / density - PAD_DP).coerceAtLeast(0f)
      val end = ((width - content.last) / density - PAD_DP).coerceAtLeast(0f)
      RcComposePlayer(
        bytes,
        modifier = Modifier.fillMaxSize().padding(start = start.dp, end = end.dp),
        namedValues = named,
      )
    }
  }

  /** The bar with [values] (from [StatusBarValues]), transparent where it draws nothing. */
  fun render(values: Map<String, RcNamedValue>): Image {
    named.putAll(values)
    // The player reads its named values in a frame after they are set: a few settle it.
    var image = scene.render(time)
    repeat(FRAMES) {
      time += FRAME_NANOS
      image.close()
      image = scene.render(time)
    }
    return image
  }

  override fun close() {
    scene.close()
  }

  private companion object {
    /** The horizontal padding [StatusBarDocument] gives its row. */
    const val PAD_DP = 16f
    const val FRAMES = 20
    const val FRAME_NANOS = 16_000_000L

    /** Written once per host: the document has no state of its own. */
    val document: ByteArray by lazy { StatusBarDocument.capture() }
  }
}
