package ee.schimke.composeai.cli.simulator.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlin.math.roundToInt

/** What the window passes on: input in device pixels, resizes in dp, and the window's life. */
internal interface DesktopInput {
  fun touch(action: String, x: Int, y: Int)

  fun longPress(x: Int, y: Int)

  fun scroll(x: Int, y: Int, vscroll: Double, hscroll: Double)

  fun text(text: String)

  fun key(key: KeyMapping.Key)

  fun resize(widthDp: Int, heightDp: Int, dpi: Int)

  fun focusGained()

  /** A person changed a control panel's value ([ControlsWindow]): `controls` `set`. */
  fun control(panel: String, key: String, value: kotlinx.serialization.json.JsonPrimitive) {}

  fun closing()

  /** The desk clock's: the watch to ambient ([on]) or awake, as idling or a hover asks. */
  fun ambient(on: Boolean) {}

  /** The desk clock's: a click on the face at device pixels, for a complication's tap action. */
  fun faceTap(x: Int, y: Int) {}

  /** The desk clock's: back to the face, from whatever a complication's tap opened. */
  fun home() {}

  /** The desk clock's complication slots and their choices, once its face is set. */
  fun complications(): DeskClockComplications? = null

  /** The desk clock's face style, once its face is set. */
  fun style(): DeskClockStyle? = null
}

/**
 * What the shell ([DesktopSession]) needs of its window: an app's resizable [DesktopWindow], the
 * desk clock's round [DeskClockWindow], or no window at all ([StillWriter]).
 */
internal interface ShellWindow {
  /** The owner of the host's dialogs; null without one. */
  val owner: java.awt.Frame?

  /** Host pixels per window point. */
  val scale: Double

  /** The device's density for this screen. */
  val dpi: Int

  /** Whether the device's display follows the window's size ([DesktopInput.resize]). */
  val resizesDevice: Boolean
    get() = true

  fun show()

  fun close()

  fun setTitle(title: String)

  fun notice(message: String)

  fun panelSizeDp(): Dimension

  fun panelOnScreen(): java.awt.Point?

  fun resizePanel(widthDp: Int, heightDp: Int)

  fun stats(): Map<String, Any>

  /** The screen's state as the simulator reported it (`on`, `ambient`, `off`). */
  fun screenState(state: String) {}

  /** A control panel as the `controls` command or event describes it; see [ControlsWindow]. */
  fun controls(panel: kotlinx.serialization.json.JsonObject) {}

  /** What the window adds to the `desktop` command's answer. */
  fun describe(): Map<String, Any> = emptyMap()
}

/**
 * The desktop shell's window: the app's frames, read from the simulator's frame file ([frames], by
 * [FrameReader]) and drawn one device pixel per screen pixel, so [scale] is the host's own (2 on a
 * Retina or 200% screen) and the device's density follows it ([dpi]). Resizing the window resizes
 * the device's display, once a drag has rested for [RESIZE_DEBOUNCE_MS]; until the app redraws at
 * the new size, the last frame stays where it was, not stretched.
 *
 * Mouse and keys go to [input] in device pixels: the left button touches, the right one long
 * presses (Android's context menu), the wheel scrolls under the pointer, typed characters are typed
 * (`keyTyped`, so the host's layout and input method decide what they are), and the keys
 * [KeyMapping] maps are pressed. A status line along the bottom shows what the shell did for the
 * app (a link opened, a file saved) and, from the View menu, the frame rate.
 */
internal class DesktopWindow(
  private val frames: File,
  title: String,
  initialWidthDp: Int,
  initialHeightDp: Int,
  private val input: DesktopInput,
  icons: List<java.awt.Image> = emptyList(),
) : ShellWindow {
  val frame = JFrame(title)
  override val owner: java.awt.Frame
    get() = frame

  private val panel = FramePanel()
  private val controlPanels =
    ControlsWindow(frame) { id, key, value -> input.control(id, key, value) }
  private val status = JLabel(" ")
  private val stats = FrameStats()
  @Volatile private var closed = false
  @Volatile var showStats = false

  /** Host pixels per window point: the screen's scale factor. */
  override val scale: Double
    get() = frame.graphicsConfiguration?.defaultTransform?.scaleX?.takeIf { it > 0 } ?: 1.0

  /** The device's density for this screen: 160 dpi a window point. */
  override val dpi: Int
    get() = (DEFAULT_DPI * scale).roundToInt()

  init {
    panel.preferredSize = Dimension(initialWidthDp, initialHeightDp)
    panel.background = Color.WHITE
    panel.isFocusable = true
    panel.focusTraversalKeysEnabled = false
    status.border = BorderFactory.createEmptyBorder(2, 6, 2, 6)
    frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    frame.contentPane.add(panel, BorderLayout.CENTER)
    frame.contentPane.add(status, BorderLayout.SOUTH)
    frame.jMenuBar = menus()
    frame.addWindowListener(
      object : WindowAdapter() {
        override fun windowClosing(e: WindowEvent) {
          input.closing()
        }

        override fun windowActivated(e: WindowEvent) {
          input.focusGained()
        }
      },
    )
    installInput()
    installResize()
    if (icons.isNotEmpty()) {
      frame.iconImages = icons
      // The Dock's (macOS) and taskbar's icon, where the platform lets an app set it.
      runCatching {
        if (
          java.awt.Taskbar.isTaskbarSupported() &&
            java.awt.Taskbar.getTaskbar().isSupported(java.awt.Taskbar.Feature.ICON_IMAGE)
        ) {
          java.awt.Taskbar.getTaskbar().iconImage = icons.maxBy { it.getWidth(null) }
        }
      }
    }
  }

  override fun show() {
    SwingUtilities.invokeLater {
      frame.pack()
      frame.setLocationRelativeTo(null)
      val placed = frame.location
      frame.isVisible = true
      panel.requestFocusInWindow()
      // Placed again once shown: without a window manager (Xvfb), the first configure event can
      // leave Java believing the window is at (0, 0) when it is where it was put, and every click
      // the panel's position is worked out from would miss. A no-op where the two agree.
      Timer(SETTLE_PLACEMENT_MS) { if (frame.location != placed) frame.location = placed }
        .apply { isRepeats = false }
        .start()
    }
    Thread(::pollFrames, "desktop-frames").apply {
      isDaemon = true
      priority = Thread.MAX_PRIORITY - 1
      start()
    }
  }

  override fun close() {
    closed = true
    controlPanels.close()
    SwingUtilities.invokeLater { frame.dispose() }
  }

  override fun setTitle(title: String) = SwingUtilities.invokeLater { frame.title = title }

  override fun controls(panel: kotlinx.serialization.json.JsonObject) = controlPanels.update(panel)

  /** A message for the status line, shown for a few seconds. */
  override fun notice(message: String) = SwingUtilities.invokeLater {
    status.text = message
    noticeTimer.restart()
  }

  /** The panel's size in window points, which is the device's in dp. */
  override fun panelSizeDp(): Dimension = panel.size

  /** Where the panel's top-left corner is on the screen, in window points; null while hidden. */
  override fun panelOnScreen(): java.awt.Point? = onEdt {
    if (!panel.isShowing) return@onEdt null
    // The frame's location as Java placed it, and the panel's offset in it: the peer's own answer
    // (locationOnScreen) can lag the move, without a window manager, until the X server confirms.
    val offset = SwingUtilities.convertPoint(panel, 0, 0, frame)
    java.awt.Point(frame.x + offset.x, frame.y + offset.y)
  }

  /** Sizes the window so the panel, and so the device, is [widthDp] by [heightDp]. */
  override fun resizePanel(widthDp: Int, heightDp: Int) = SwingUtilities.invokeLater {
    panel.preferredSize = Dimension(widthDp, heightDp)
    frame.pack()
    // Grown past the screen's edge: back onto it, title bar first.
    val screen = frame.graphicsConfiguration.bounds
    val x = frame.x.coerceAtMost(screen.x + screen.width - frame.width).coerceAtLeast(screen.x)
    val y = frame.y.coerceAtMost(screen.y + screen.height - frame.height).coerceAtLeast(screen.y)
    frame.setLocation(x, y)
  }

  private fun <T> onEdt(body: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return body()
    var result: T? = null
    SwingUtilities.invokeAndWait { result = body() }
    @Suppress("UNCHECKED_CAST")
    return result as T
  }

  override fun stats() = stats.snapshot()

  private val noticeTimer =
    Timer(NOTICE_MS) { status.text = if (showStats) stats.line() else " " }
      .apply { isRepeats = false }

  private fun menus() =
    javax.swing.JMenuBar().apply {
      add(
        javax.swing.JMenu("View").apply {
          add(
            javax.swing.JMenuItem("Controls").apply {
              toolTipText = "The app's simulated sensors and services: steps, location, …"
              addActionListener { controlPanels.toggle() }
            },
          )
          add(
            javax.swing.JCheckBoxMenuItem("Frame stats").apply {
              addActionListener {
                showStats = isSelected
                status.text = if (showStats) stats.line() else " "
              }
            },
          )
        },
      )
    }

  // ---- frames ----------------------------------------------------------------------------------

  private val lock = Any()
  /** Images neither shown nor waiting to be: the reader writes into one of these. */
  private val spare = ArrayDeque<BufferedImage>()
  private var pending: FrameReader.Frame? = null
  private var shown: FrameReader.Frame? = null

  private fun pollFrames() {
    FrameReader(frames).use { reader ->
      var idle = 0
      while (!closed) {
        val recycle = synchronized(lock) { spare.removeFirstOrNull() }
        val next = reader.read(recycle)
        if (next == null) {
          if (recycle != null) synchronized(lock) { spare.addFirst(recycle) }
          idle++
          // Quick to notice a frame while the app is drawing; easy on the CPU when it is still.
          Thread.sleep(if (idle < IDLE_POLLS) BUSY_POLL_MS else IDLE_POLL_MS)
          continue
        }
        idle = 0
        synchronized(lock) {
          pending?.let { spare.addLast(it.image) }
          pending = next
        }
        panel.repaint()
      }
    }
  }

  private inner class FramePanel : JComponent() {
    override fun paintComponent(g: Graphics) {
      val current =
        synchronized(lock) {
          pending?.let { next ->
            shown?.let { spare.addLast(it.image) }
            shown = next
            pending = null
          }
          shown
        }
      g.color = background
      g.fillRect(0, 0, width, height)
      if (current == null) return
      val g2 = g as Graphics2D
      val s = scale
      val w = current.image.width / s
      val h = current.image.height / s
      if (s != 1.0) {
        g2.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION,
          RenderingHints.VALUE_INTERPOLATION_BILINEAR,
        )
      }
      g2.drawImage(current.image, 0, 0, w.roundToInt(), h.roundToInt(), null)
      stats.painted(current)
      if (showStats && !noticeTimer.isRunning) status.text = stats.line()
    }
  }

  // ---- input -----------------------------------------------------------------------------------

  private fun devicePoint(e: MouseEvent): Pair<Int, Int> =
    (e.x * scale).roundToInt() to (e.y * scale).roundToInt()

  private fun installInput() {
    val mouse =
      object : MouseAdapter() {
        var down = false

        override fun mousePressed(e: MouseEvent) {
          panel.requestFocusInWindow()
          val (x, y) = devicePoint(e)
          when (e.button) {
            MouseEvent.BUTTON1 -> {
              down = true
              input.touch("down", x, y)
            }
            MouseEvent.BUTTON3 -> input.longPress(x, y)
            // The mouse's back button.
            4 -> input.key(KeyMapping.Key("BACK"))
          }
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
          val (x, y) = devicePoint(e)
          // AWT's positive rotation scrolls down; Android's positive VSCROLL scrolls up.
          val notches = -e.preciseWheelRotation
          if (e.isShiftDown) input.scroll(x, y, 0.0, notches) else input.scroll(x, y, notches, 0.0)
        }
      }
    panel.addMouseListener(mouse)
    panel.addMouseMotionListener(mouse)
    panel.addMouseWheelListener(mouse)
    val shortcutMask = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
    panel.addKeyListener(
      object : KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
          val shortcut = e.modifiersEx and shortcutMask != 0
          KeyMapping.key(e.keyCode, shortcut, e.isShiftDown)?.let {
            input.key(it)
            e.consume()
          }
        }

        override fun keyTyped(e: KeyEvent) {
          val modifiers = e.modifiersEx and (shortcutMask or InputEvent.ALT_DOWN_MASK)
          if (modifiers != 0 && e.modifiersEx and InputEvent.ALT_GRAPH_DOWN_MASK == 0) return
          if (KeyMapping.typeable(e.keyChar)) input.text(e.keyChar.toString())
        }
      },
    )
  }

  private fun installResize() {
    val debounce =
      Timer(RESIZE_DEBOUNCE_MS) {
          val size = panel.size
          if (size.width > 0 && size.height > 0) input.resize(size.width, size.height, dpi)
        }
        .apply { isRepeats = false }
    panel.addComponentListener(
      object : ComponentAdapter() {
        override fun componentResized(e: ComponentEvent) {
          if (panel.isShowing) debounce.restart()
        }
      },
    )
  }

  /** Frames drawn per second and how long each took from capture to the screen. */
  class FrameStats {
    private val times = ArrayDeque<Long>()
    private val latencies = ArrayDeque<Long>()
    private var writeMicros = 0
    private var painted = 0L
    private var last: FrameReader.Frame? = null

    /** A paint of [frame]; a repaint of the frame already counted (an expose) is not a frame. */
    @Synchronized
    fun painted(frame: FrameReader.Frame) {
      if (frame === last) return
      last = frame
      val now = System.nanoTime()
      times.addLast(now)
      latencies.addLast(now - frame.capturedNanos)
      writeMicros = frame.writeMicros
      painted++
      while (times.isNotEmpty() && now - times.first() > WINDOW_NANOS) {
        times.removeFirst()
        latencies.removeFirst()
      }
    }

    @Synchronized
    fun snapshot(): Map<String, Any> {
      val sorted = latencies.sorted()
      fun ms(n: Long) = (n / 10_000) / 100.0
      return mapOf(
        "framesPainted" to painted,
        "fps" to times.size * 1_000_000_000.0 / WINDOW_NANOS,
        "latencyMsMedian" to (sorted.getOrNull(sorted.size / 2)?.let(::ms) ?: 0.0),
        "latencyMsP90" to (sorted.getOrNull(sorted.size * 9 / 10)?.let(::ms) ?: 0.0),
        "writeMs" to writeMicros / 1000.0,
      )
    }

    fun line(): String {
      val s = snapshot()
      return "%.0f fps · capture to screen %.1f ms (p90 %.1f) · write %.2f ms"
        .format(s["fps"], s["latencyMsMedian"], s["latencyMsP90"], s["writeMs"])
    }

    companion object {
      private const val WINDOW_NANOS = 2_000_000_000L
    }
  }

  companion object {
    const val DEFAULT_DPI = 160
    const val RESIZE_DEBOUNCE_MS = 150
    private const val SETTLE_PLACEMENT_MS = 300
    private const val NOTICE_MS = 4_000
    private const val BUSY_POLL_MS = 2L
    private const val IDLE_POLL_MS = 8L
    /** Polls without a frame before slowing down: about a quarter of a second. */
    private const val IDLE_POLLS = 125
  }
}
