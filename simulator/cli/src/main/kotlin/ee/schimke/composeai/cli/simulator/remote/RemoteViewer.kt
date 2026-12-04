package ee.schimke.composeai.cli.simulator.remote

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A desktop window onto a remote session: each device's frames as the service streams them, and the
 * mouse, wheel and keyboard sent back as the browser viewer sends them (`touch`, `scroll` or
 * `rotary`, `text`, `key`), with Back, Home and the watch's crown and side button.
 *
 * A device with more than its own display (a phone with AI glasses connected) gets a switch, as the
 * page has: the service's `view` message picks the display the device's frames and input are.
 * Showing the glasses, the wheel and the arrows stroke their touchpad (`touchpad`) and Enter or
 * Space taps it, as on the glasses.
 */
internal class RemoteViewer
private constructor(
  private val frame: JFrame,
  private val panels: Map<String, ScreenPanel>,
  private val switches: Map<String, JPanel>,
  private val send: (JsonObject) -> Unit,
) {
  data class Screen(
    val device: String,
    val widthPx: Int,
    val heightPx: Int,
    val round: Boolean,
    /** The device's displays, its own first, when it has more than one; else empty. */
    val displays: List<ShownDisplay> = emptyList(),
    /** The display the device's frames are now, of [displays]. */
    val display: Int? = null,
  )

  data class ShownDisplay(val id: Int, val name: String, val widthPx: Int, val heightPx: Int)

  /** A lane from the service: each device's displays and the one it shows now. */
  fun lane(devices: List<Screen>) = SwingUtilities.invokeLater {
    var changed = false
    for (d in devices) {
      val panel = panels[d.device] ?: continue
      val shown = d.displays.firstOrNull { it.id == d.display }
      panel.glasses = shown?.name == GLASSES_DISPLAY
      val row = switches[d.device] ?: continue
      row.removeAll()
      d.displays.forEachIndexed { i, display ->
        row.add(
          JToggleButton(label(d.device, display, i)).apply {
            toolTipText = "${display.name} (${display.widthPx}×${display.heightPx})"
            isFocusable = false
            isSelected = display.id == d.display
            addActionListener {
              isSelected = display.id == d.display
              if (display.id != d.display) {
                val message = buildJsonObject {
                  put("type", "view")
                  put("device", d.device)
                  put("display", display.id)
                }
                SENDER.execute { send(message) }
              }
              panel.requestFocusInWindow()
            }
          },
        )
      }
      row.isVisible = d.displays.size > 1
      changed = true
    }
    if (changed) {
      frame.contentPane.revalidate()
      frame.pack()
    }
  }

  /** A frame from the service for [device], PNG or JPEG. */
  fun frame(device: String, bytes: ByteArray) {
    val image = runCatching { ImageIO.read(bytes.inputStream()) }.getOrNull() ?: return
    SwingUtilities.invokeLater { panels[device]?.show(image) }
  }

  fun close() = SwingUtilities.invokeLater { frame.dispose() }

  private class ScreenPanel(
    val screen: Screen,
    val scale: Double,
    private val send: (JsonObject) -> Unit,
    private val commands: Set<String>,
  ) : JPanel() {
    @Volatile private var image: BufferedImage? = null
    /** The device shows AI glasses' display: the wheel and the arrows stroke the touchpad. */
    @Volatile var glasses = false
    private var lastStroke = 0L
    private var deviceW = screen.widthPx.coerceAtLeast(1)
    private var deviceH = screen.heightPx.coerceAtLeast(1)
    private var pendingMove: Pair<Double, Double>? = null
    private var typed = StringBuilder()

    private val moveTimer = Timer(16) { flushMove() }.apply { isRepeats = false }
    private val textTimer = Timer(60) { flushText() }.apply { isRepeats = false }

    init {
      preferredSize = Dimension((deviceW * scale).toInt(), (deviceH * scale).toInt())
      background = Color.BLACK
      isFocusable = true
      val mouse =
        object : MouseAdapter() {
          override fun mousePressed(e: MouseEvent) {
            if (!SwingUtilities.isLeftMouseButton(e)) return
            requestFocusInWindow()
            val (x, y) = point(e)
            fire("touch") {
              put("action", "down")
              put("x", x)
              put("y", y)
            }
          }

          override fun mouseDragged(e: MouseEvent) {
            if (!SwingUtilities.isLeftMouseButton(e)) return
            pendingMove = point(e)
            if (!moveTimer.isRunning) moveTimer.start()
          }

          override fun mouseReleased(e: MouseEvent) {
            if (!SwingUtilities.isLeftMouseButton(e)) return
            moveTimer.stop()
            flushMove()
            val (x, y) = point(e)
            fire("touch") {
              put("action", "up")
              put("x", x)
              put("y", y)
            }
          }

          override fun mouseWheelMoved(e: MouseWheelEvent) {
            val notches = e.preciseWheelRotation
            if (notches == 0.0) return
            if (glasses && "touchpad" in commands) {
              stroke(if (notches > 0) "swipe_forward" else "swipe_backward")
            } else if (screen.device == "watch") {
              fire("rotary") {
                put("delta", (-notches).coerceIn(-20.0, 20.0))
                put("count", 1)
                put("settleMs", 0)
              }
            } else if ("scroll" in commands) {
              val (x, y) = point(e)
              val amount = (-notches).coerceIn(-50.0, 50.0)
              fire("scroll") {
                put("x", x)
                put("y", y)
                if (e.isShiftDown) {
                  put("vscroll", 0)
                  put("hscroll", -amount)
                } else {
                  put("vscroll", amount)
                  put("hscroll", 0)
                }
              }
            }
          }
        }
      addMouseListener(mouse)
      addMouseMotionListener(mouse)
      addMouseWheelListener(mouse)
      addKeyListener(
        object : KeyAdapter() {
          override fun keyPressed(e: KeyEvent) {
            if (e.isControlDown || e.isMetaDown || e.isAltDown) return
            val key = KEYS[e.keyCode]
            val gesture = STROKES[e.keyCode].takeIf { glasses && !e.isShiftDown }
            when {
              gesture != null && "touchpad" in commands -> {
                flushText()
                stroke(gesture)
                e.consume()
              }
              e.keyCode == KeyEvent.VK_ESCAPE -> {
                flushText()
                fire("back") {}
              }
              key != null -> {
                flushText()
                fire("key") { put("key", key) }
              }
            }
          }

          override fun keyTyped(e: KeyEvent) {
            if (e.isControlDown || e.isMetaDown || e.isAltDown) return
            val c = e.keyChar
            // Space taps the glasses' touchpad rather than typing.
            if (glasses && c == ' ' && "touchpad" in commands) return
            if (c == KeyEvent.CHAR_UNDEFINED || c.code < 0x20 || c.code == 0x7f) return
            typed.append(c)
            if (!textTimer.isRunning) textTimer.start()
          }
        },
      )
    }

    fun show(next: BufferedImage) {
      if (next.width != deviceW || next.height != deviceH) {
        // A rotation, or a display resized: the device's own pixels set the coordinates.
        deviceW = next.width
        deviceH = next.height
        preferredSize = Dimension((deviceW * scale).toInt(), (deviceH * scale).toInt())
        revalidate()
        SwingUtilities.getWindowAncestor(this)?.pack()
      }
      image = next
      repaint()
    }

    override fun paintComponent(g: Graphics) {
      super.paintComponent(g)
      val img = image ?: return
      val g2 = g as Graphics2D
      g2.setRenderingHint(
        RenderingHints.KEY_INTERPOLATION,
        RenderingHints.VALUE_INTERPOLATION_BILINEAR,
      )
      g2.drawImage(img, 0, 0, width, height, null)
    }

    private fun point(e: MouseEvent): Pair<Double, Double> {
      val x = (e.x.toDouble() / width.coerceAtLeast(1) * deviceW).coerceIn(0.0, deviceW.toDouble())
      val y = (e.y.toDouble() / height.coerceAtLeast(1) * deviceH).coerceIn(0.0, deviceH.toDouble())
      return Math.round(x * 10) / 10.0 to Math.round(y * 10) / 10.0
    }

    /** A touchpad stroke, at most one a stroke's length (150 ms) apart. */
    private fun stroke(gesture: String) {
      val now = System.nanoTime() / 1_000_000
      if (now - lastStroke < STROKE_MS) return
      lastStroke = now
      fire("touchpad") { put("gesture", gesture) }
    }

    private fun flushMove() {
      val (x, y) = pendingMove ?: return
      pendingMove = null
      fire("touch") {
        put("action", "move")
        put("x", x)
        put("y", y)
      }
    }

    private fun flushText() {
      textTimer.stop()
      if (typed.isEmpty()) return
      val text = typed.toString()
      typed = StringBuilder()
      fire("text") { put("text", text) }
    }

    fun fire(cmd: String, args: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
      val message = buildJsonObject {
        put("type", "command")
        put("cmd", cmd)
        put("device", screen.device)
        args()
      }
      // Off the event thread, since the socket's send waits for the network, but in order.
      SENDER.execute { send(message) }
    }
  }

  companion object {
    /** One thread for everything the window sends, so a gesture's down, moves and up keep order. */
    private val SENDER = Executors.newSingleThreadExecutor {
      Thread(it, "remote-viewer-send").apply { isDaemon = true }
    }

    /** The display AI glasses connect, as Glasses Core names it. */
    private const val GLASSES_DISPLAY = "ProjectionDisplay"
    private const val STROKE_MS = 150L

    /** The keys that stroke the glasses' touchpad while the device shows them. */
    private val STROKES =
      mapOf(
        KeyEvent.VK_RIGHT to "swipe_forward",
        KeyEvent.VK_LEFT to "swipe_backward",
        KeyEvent.VK_UP to "swipe_up",
        KeyEvent.VK_DOWN to "swipe_down",
        KeyEvent.VK_ENTER to "tap",
        KeyEvent.VK_SPACE to "tap",
      )

    /**
     * A display's switch label: the device for its own, Glasses for the glasses', else its name.
     */
    private fun label(device: String, display: ShownDisplay, index: Int): String =
      when {
        index == 0 -> device.replaceFirstChar(Char::uppercase)
        display.name == GLASSES_DISPLAY -> "Glasses"
        else -> display.name
      }

    private val KEYS =
      mapOf(
        KeyEvent.VK_BACK_SPACE to "DEL",
        KeyEvent.VK_DELETE to "FORWARD_DEL",
        KeyEvent.VK_ENTER to "ENTER",
        KeyEvent.VK_TAB to "TAB",
        KeyEvent.VK_UP to "DPAD_UP",
        KeyEvent.VK_DOWN to "DPAD_DOWN",
        KeyEvent.VK_LEFT to "DPAD_LEFT",
        KeyEvent.VK_RIGHT to "DPAD_RIGHT",
        KeyEvent.VK_HOME to "MOVE_HOME",
        KeyEvent.VK_END to "MOVE_END",
        KeyEvent.VK_PAGE_UP to "PAGE_UP",
        KeyEvent.VK_PAGE_DOWN to "PAGE_DOWN",
      )

    /**
     * Opens the window, or returns null (saying why on stderr) where there is no display. [send]
     * takes a socket message; [onClose] runs when the window is closed.
     */
    fun open(
      title: String,
      devices: List<Screen>,
      launcher: Boolean,
      commands: Set<String>,
      send: (JsonObject) -> Unit,
      onClose: () -> Unit,
    ): RemoteViewer? {
      if (GraphicsEnvironment.isHeadless()) {
        System.err.println("[remote] no display for --window; running without one")
        return null
      }
      var viewer: RemoteViewer? = null
      SwingUtilities.invokeAndWait {
        val screenH = Toolkit.getDefaultToolkit().screenSize.height
        val frame = JFrame(title)
        frame.defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
        val row = JPanel(FlowLayout(FlowLayout.CENTER, 16, 8))
        val panels = LinkedHashMap<String, ScreenPanel>()
        val switches = LinkedHashMap<String, JPanel>()
        for (d in devices) {
          val maxH = (screenH * 0.8).coerceAtMost(if (d.device == "watch") 454.0 else 960.0)
          val scale = (maxH / d.heightPx.coerceAtLeast(1)).coerceAtMost(1.0)
          val panel = ScreenPanel(d, scale, send, commands)
          panels[d.device] = panel
          val column = JPanel(BorderLayout(0, 6))
          val head = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
          head.add(JLabel(d.device))
          // Filled by [lane]: the device's displays, for one with more than its own.
          val views = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isVisible = false }
          head.add(views)
          switches[d.device] = views
          column.add(head, BorderLayout.NORTH)
          panel.border = BorderFactory.createLineBorder(Color.DARK_GRAY)
          column.add(panel, BorderLayout.CENTER)
          val keys = JPanel(FlowLayout(FlowLayout.CENTER, 4, 0))
          fun button(
            text: String,
            tip: String,
            cmd: String,
            args: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
          ) {
            keys.add(
              JButton(text).apply {
                toolTipText = tip
                isFocusable = false
                addActionListener { panel.fire(cmd, args) }
              },
            )
          }
          button("◁", "Back", "back")
          if (launcher) button("○", "Home", "home")
          if (d.device == "phone" && "rotate" in commands) button("⟳", "Rotate", "rotate")
          if (d.device == "watch") {
            button("▲", "Crown up", "rotary") {
              put("delta", 1)
              put("count", 3)
            }
            button("▼", "Crown down", "rotary") {
              put("delta", -1)
              put("count", 3)
            }
            button("●", "Side button", "key") { put("key", "STEM_PRIMARY") }
          }
          column.add(keys, BorderLayout.SOUTH)
          row.add(column)
        }
        frame.contentPane.add(row)
        frame.addWindowListener(
          object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent) = onClose()

            override fun windowIconified(e: WindowEvent) = visibility(false)

            override fun windowDeiconified(e: WindowEvent) = visibility(true)

            // Minimised, the session stops sending frames and pauses, as a hidden page's does.
            private fun visibility(visible: Boolean) {
              val message = buildJsonObject {
                put("type", "visibility")
                put("visible", visible)
              }
              SENDER.execute { send(message) }
            }
          },
        )
        frame.pack()
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
        panels.values.firstOrNull()?.requestFocusInWindow()
        viewer = RemoteViewer(frame, panels, switches, send).also { it.lane(devices) }
      }
      return viewer
    }
  }
}
