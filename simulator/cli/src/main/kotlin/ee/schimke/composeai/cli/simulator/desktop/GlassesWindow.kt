package ee.schimke.composeai.cli.simulator.desktop

import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import kotlin.math.roundToInt

/**
 * The connected AI glasses' display beside a desktop app's window (`--desktop` on a glasses app's
 * phone half): the frames the simulator streams for it ([frames], `Displays`' glasses stream),
 * drawn one device pixel per screen pixel at [scale], at the glasses' fixed size.
 *
 * Input goes to the glasses' display: the left button touches it, the wheel and the arrows stroke
 * the touchpad and Enter or Space taps it ([GlassesInput]), Escape and Backspace go back.
 */
internal class GlassesWindow(
  private val frames: File,
  title: String,
  private val scale: () -> Double,
  private val input: Input,
) {
  /** Where the window's input goes: the session, for the glasses' display. */
  interface Input {
    fun touch(action: String, x: Int, y: Int)

    fun touchpad(gesture: String)

    fun back()
  }

  val frame = JFrame(title)
  private val panel = Panel()
  private val throttle = GlassesInput.Throttle()
  @Volatile private var closed = false
  @Volatile private var image: BufferedImage? = null

  init {
    panel.preferredSize = Dimension(GlassesInput.WIDTH_DP, GlassesInput.HEIGHT_DP)
    panel.background = Color.BLACK
    panel.isFocusable = true
    panel.focusTraversalKeysEnabled = false
    // Closing hides it; the glasses stay connected, as taking them off leaves them paired.
    frame.defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
    frame.isResizable = false
    frame.contentPane.add(panel)
    installInput()
  }

  /**
   * Shows the window to the left of [beside] (the right is where the Controls window docks), or to
   * its right where the screen has no room on the left, and starts its frames.
   */
  fun show(beside: java.awt.Window?) {
    SwingUtilities.invokeLater {
      frame.pack()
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
        image = next.image
        panel.repaint()
      }
    }
  }

  private inner class Panel : JComponent() {
    override fun paintComponent(g: Graphics) {
      g.color = background
      g.fillRect(0, 0, width, height)
      val current = image ?: return
      val s = scale()
      val g2 = g as Graphics2D
      if (s != 1.0) {
        g2.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION,
          RenderingHints.VALUE_INTERPOLATION_BILINEAR,
        )
      }
      g2.drawImage(
        current,
        0,
        0,
        (current.width / s).roundToInt(),
        (current.height / s).roundToInt(),
        null,
      )
    }
  }

  private fun devicePoint(e: MouseEvent): Pair<Int, Int> =
    (e.x * scale()).roundToInt() to (e.y * scale()).roundToInt()

  private fun installInput() {
    val mouse =
      object : MouseAdapter() {
        var down = false

        override fun mousePressed(e: MouseEvent) {
          panel.requestFocusInWindow()
          if (e.button != MouseEvent.BUTTON1) return
          down = true
          val (x, y) = devicePoint(e)
          input.touch("down", x, y)
        }

        override fun mouseDragged(e: MouseEvent) {
          if (!down) return
          val (x, y) = devicePoint(e)
          input.touch("move", x, y)
        }

        override fun mouseReleased(e: MouseEvent) {
          if (e.button != MouseEvent.BUTTON1 || !down) return
          down = false
          val (x, y) = devicePoint(e)
          input.touch("up", x, y)
        }

        override fun mouseWheelMoved(e: MouseWheelEvent) {
          val gesture = GlassesInput.gestureForWheel(e.wheelRotation) ?: return
          if (throttle.pass()) input.touchpad(gesture)
        }
      }
    panel.addMouseListener(mouse)
    panel.addMouseMotionListener(mouse)
    panel.addMouseWheelListener(mouse)
    panel.addKeyListener(
      object : KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
          val gesture = GlassesInput.gestureForKey(e.keyCode, e.modifiersEx)
          when {
            // A held key repeats faster than a stroke plays: at most one per stroke's length.
            gesture != null -> if (throttle.pass()) input.touchpad(gesture)
            e.keyCode == KeyEvent.VK_ESCAPE || e.keyCode == KeyEvent.VK_BACK_SPACE -> input.back()
            else -> return
          }
          e.consume()
        }
      },
    )
  }

  companion object {
    /** Pixels between the app's window and the glasses'. */
    private const val GAP = 16
    private const val POLL_MS = 16L
  }
}
