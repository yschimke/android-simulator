package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import java.awt.Dimension
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.io.File
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import kotlin.math.roundToInt

/**
 * The connected AI glasses' display beside a desktop app's window (`--desktop` on a glasses app's
 * phone half): the frames the simulator streams for it ([frames], `Displays`' glasses stream),
 * drawn one device pixel per screen pixel at the window's own AWT scale ([scale]; never the host's
 * fractional extra, which the phone window adds), at the glasses' fixed size, in a Compose
 * Multiplatform window.
 *
 * Input goes to the glasses' display: the left button touches it, the wheel and the arrows stroke
 * the touchpad and Enter or Space taps it ([GlassesInput]), Escape and Backspace go back.
 */
internal class GlassesWindow(
  private val frames: File,
  title: String,
  private val input: Input,
) {
  /** Host pixels per window point, as AWT applies it. */
  private fun scale(): Double =
    frame.graphicsConfiguration?.defaultTransform?.scaleX?.takeIf { it > 0 } ?: 1.0

  /** Where the window's input goes: the session, for the glasses' display. */
  interface Input {
    fun touch(action: String, x: Int, y: Int)

    fun touchpad(gesture: String)

    fun back()
  }

  val frame: ComposeWindow = onEdt { ComposeWindow() }
  private val throttle = GlassesInput.Throttle()
  @Volatile private var closed = false
  private var bitmap by mutableStateOf<ImageBitmap?>(null)

  init {
    onEdt {
      frame.title = title
      // Closing hides it; the glasses stay connected, as taking them off leaves them paired.
      frame.defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
      frame.isResizable = false
      frame.contentPane.preferredSize = Dimension(GlassesInput.WIDTH_DP, GlassesInput.HEIGHT_DP)
      frame.setContent { Content() }
    }
  }

  /**
   * Shows the window to the left of [beside] (the right is where the Controls window docks), or to
   * its right where the screen has no room on the left, and starts its frames.
   */
  fun show(beside: java.awt.Window?) {
    SwingUtilities.invokeLater {
      // The glasses' display is a fixed size: not enlarged by the host's fractional scale.
      sizeComposeWindowContent(frame, GlassesInput.WIDTH_DP, GlassesInput.HEIGHT_DP, extra = 1.0)
      if (beside != null) {
        val screen = beside.graphicsConfiguration.bounds
        val left = beside.x - frame.width - GAP
        val x = if (left >= screen.x) left else beside.x + beside.width + GAP
        frame.setLocation(x, beside.y)
      } else frame.setLocationRelativeTo(null)
      frame.isVisible = true
    }
    Thread(::pollFrames, "desktop-glasses-frames").apply {
      isDaemon = true
      start()
    }
  }

  fun close() {
    closed = true
    SwingUtilities.invokeLater { frame.dispose() }
  }

  private fun pollFrames() {
    FrameReader(frames).use { reader ->
      while (!closed) {
        val next = reader.read(null)
        if (next == null) {
          Thread.sleep(POLL_MS)
          continue
        }
        val image = next.image.toComposeImageBitmap()
        SwingUtilities.invokeLater { bitmap = image }
      }
    }
  }

  @OptIn(ExperimentalComposeUiApi::class)
  @Composable
  private fun Content() {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Box(
      modifier =
        Modifier.fillMaxSize()
          .background(Color.Black)
          .focusRequester(focusRequester)
          .focusable()
          .onPreviewKeyEvent { keyEvent ->
            val awt = keyEvent.awtEventOrNull as? KeyEvent ?: return@onPreviewKeyEvent false
            if (awt.id != KeyEvent.KEY_PRESSED) return@onPreviewKeyEvent false
            val gesture = GlassesInput.gestureForKey(awt.keyCode, awt.modifiersEx)
            when {
              // A held key repeats faster than a stroke plays: at most one per stroke's length.
              gesture != null -> {
                if (throttle.pass()) input.touchpad(gesture)
                true
              }
              awt.keyCode == KeyEvent.VK_ESCAPE || awt.keyCode == KeyEvent.VK_BACK_SPACE -> {
                input.back()
                true
              }
              else -> false
            }
          }
          .pointerInput(Unit) {
            var down = false
            awaitPointerEventScope {
              while (true) {
                val event = awaitPointerEvent()
                val awt = event.awtEventOrNull
                when (event.type) {
                  PointerEventType.Press -> {
                    focusRequester.requestFocus()
                    val me = awt as? MouseEvent ?: continue
                    if (me.button != MouseEvent.BUTTON1) continue
                    down = true
                    val (x, y) = devicePoint(me)
                    input.touch("down", x, y)
                  }
                  PointerEventType.Move -> {
                    if (!down) continue
                    val me = awt as? MouseEvent ?: continue
                    val (x, y) = devicePoint(me)
                    input.touch("move", x, y)
                  }
                  PointerEventType.Release -> {
                    val me = awt as? MouseEvent ?: continue
                    if (me.button != MouseEvent.BUTTON1 || !down) continue
                    down = false
                    val (x, y) = devicePoint(me)
                    input.touch("up", x, y)
                  }
                  PointerEventType.Scroll -> {
                    val we = awt as? MouseWheelEvent ?: continue
                    val gesture = GlassesInput.gestureForWheel(we.wheelRotation) ?: continue
                    if (throttle.pass()) input.touchpad(gesture)
                  }
                }
              }
            }
          },
    ) {
      Canvas(modifier = Modifier.fillMaxSize()) {
        val current = bitmap ?: return@Canvas
        val dst =
          IntSize(
            (current.width * density / scale()).roundToInt().coerceAtLeast(1),
            (current.height * density / scale()).roundToInt().coerceAtLeast(1),
          )
        drawImage(image = current, dstSize = dst, filterQuality = FilterQuality.Medium)
      }
    }
  }

  private fun devicePoint(e: MouseEvent): Pair<Int, Int> =
    (e.x * scale()).roundToInt() to (e.y * scale()).roundToInt()

  companion object {
    /** Pixels between the app's window and the glasses'. */
    private const val GAP = 16
    private const val POLL_MS = 16L
  }
}
