package ee.schimke.composeai.cli.simulator.desktop

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Frame
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.Ellipse2D
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.ButtonGroup
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The desk clock's window: a watch face and nothing else, round, undecorated and (by default) on
 * top of other windows, dragged by the face and sized with the wheel or the right-click menu.
 *
 * - **Shape.** With per-pixel translucency (most compositing desktops, macOS, Windows) the face is
 *   drawn into a disc with an antialiased edge on a transparent window; with only shaped windows,
 *   the window is cut to an ellipse ([Frame.setShape], a hard edge); with neither (X11 without a
 *   compositor and no SHAPE extension), it is the square frame with the watch's black corners.
 * - **Ambient.** With no pointer over the face for [ambientAfterS] seconds, the screen locked
 *   ([HostIdle]), or the window minimized or hidden, the watch goes to ambient ([input]'s
 *   `ambient`), as a watch does when you look away; the simulator then draws once a second and the
 *   window polls for frames a few times a second. The pointer over the face wakes it.
 * - **Clicks** are taps on the face: one on a complication fires its tap action (`watchface
 *   op:tap`); a click in ambient only wakes, as a watch's first touch does. Escape goes back to the
 *   face, from whatever a tap action opened.
 *
 * [fullScreen] is the screensaver: the face centred on black over the whole screen, the pointer
 * hidden, closed by a key, a click or moving the mouse.
 */
internal class DeskClockWindow(
  private val frames: File,
  title: String,
  initialSizePt: Int,
  private val input: DesktopInput,
  icons: List<java.awt.Image> = emptyList(),
  /** Seconds without the pointer over the face before ambient; 0 for never. */
  private val ambientAfterS: Int = DeskClock.DEFAULT_AMBIENT_AFTER_S,
  private val alwaysOnTop: Boolean = true,
  private val fullScreen: Boolean = false,
  private val tray: Boolean = false,
  /** Where the window's place and size are kept between launches; null for nowhere. */
  private val stateFile: File? = null,
  private val idle: HostIdle = HostIdle.forThisHost(),
  /**
   * `auto` (translucent where Java says it can be, else clipped), `clip` (a hard-edged ellipse, for
   * X11 without a compositor, where Java reports translucency it cannot show and the corners come
   * out black) or `square`.
   */
  private val shape: String = "auto",
) : ShellWindow {

  val frame = JFrame(title)
  override val owner: Frame
    get() = frame

  private val face = FacePanel()
  @Volatile private var closed = false
  private val stats = DesktopWindow.FrameStats()

  /** The window's size across, in points. */
  @Volatile private var sizePt = initialSizePt

  /** The screen as the simulator last said: `on`, `ambient` or `off`. */
  @Volatile private var screen = "on"
  /** Ambient asked for here and not yet answered: the poll slows at once. */
  @Volatile private var ambientAsked = false
  /** "Ambient now" from the menu: hovering does not wake it until the pointer has left. */
  private var holdAmbient = false
  private var lastActivity = System.nanoTime()
  @Volatile private var hostLocked = false

  private val translucent: Boolean
  private val shaped: Boolean

  override val scale: Double
    get() = frame.graphicsConfiguration?.defaultTransform?.scaleX?.takeIf { it > 0 } ?: 1.0

  override val dpi: Int
    get() = (DesktopWindow.DEFAULT_DPI * scale).roundToInt()

  /** The face is made once for the watch's display; the window scales its frames. */
  override val resizesDevice: Boolean
    get() = false

  private var trayIcon: TrayIcon? = null

  // Before init, which builds the menu.
  private val menu = JPopupMenu()
  private val sizeItems = mutableMapOf<Int, JRadioButtonMenuItem>()
  private val ambientItem = JCheckBoxMenuItem("Ambient now")

  init {
    val device = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
    translucent =
      !fullScreen &&
        shape == "auto" &&
        runCatching {
            device.isWindowTranslucencySupported(
              GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT,
            )
          }
          .getOrDefault(false)
    shaped =
      !fullScreen &&
        !translucent &&
        shape != "square" &&
        runCatching {
            device.isWindowTranslucencySupported(
              GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT,
            )
          }
          .getOrDefault(false)
    frame.isUndecorated = true
    frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    if (translucent) frame.background = Color(0, 0, 0, 0) else frame.background = Color.BLACK
    face.isOpaque = !translucent
    face.background = Color.BLACK
    face.isFocusable = true
    frame.contentPane.add(face)
    if (icons.isNotEmpty()) frame.iconImages = icons
    frame.addWindowListener(
      object : WindowAdapter() {
        override fun windowClosing(e: WindowEvent) = input.closing()

        override fun windowIconified(e: WindowEvent) = toAmbient()

        override fun windowDeiconified(e: WindowEvent) = activity()
      },
    )
    installInput()
  }

  override fun show() {
    SwingUtilities.invokeLater {
      val saved = if (fullScreen) null else State.read(stateFile)
      if (saved != null) sizePt = saved.sizePt.coerceIn(DeskClock.MIN_SIZE, DeskClock.MAX_SIZE)
      frame.isAlwaysOnTop = if (fullScreen) true else saved?.onTop ?: alwaysOnTop
      if (fullScreen) {
        val screen = frame.graphicsConfiguration.bounds
        frame.bounds = screen
        frame.cursor =
          frame.toolkit.createCustomCursor(
            BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB),
            Point(0, 0),
            "none",
          )
      } else {
        applySize(sizePt, keepCentre = false)
        val screen = frame.graphicsConfiguration.bounds
        val place =
          saved
            ?.let { Point(it.x, it.y) }
            ?.takeIf { p ->
              GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any {
                it.defaultConfiguration.bounds.intersects(
                  java.awt.Rectangle(p.x, p.y, sizePt, sizePt),
                )
              }
            }
            // A desk clock's place: the top right corner, clear of a panel.
            ?: Point(screen.x + screen.width - sizePt - 48, screen.y + 64)
        frame.location = place
      }
      frame.isVisible = true
      face.requestFocusInWindow()
      if (fullScreen) startedAt = System.nanoTime()
      if (tray) installTray()
    }
    Thread(::pollFrames, "desk-clock-frames").apply {
      isDaemon = true
      start()
    }
    // Once a second: is anyone looking?
    Timer(1_000) { checkIdle() }.start()
    Thread(
        {
          while (!closed) {
            hostLocked = idle.locked() == true
            Thread.sleep(HostIdle.POLL_MS)
          }
        },
        "desk-clock-lock",
      )
      .apply { isDaemon = true }
      .start()
  }

  override fun close() {
    closed = true
    SwingUtilities.invokeLater {
      if (!fullScreen) State(frame.x, frame.y, sizePt, frame.isAlwaysOnTop).write(stateFile)
      trayIcon?.let { runCatching { SystemTray.getSystemTray().remove(it) } }
      frame.dispose()
    }
  }

  override fun setTitle(title: String) = SwingUtilities.invokeLater { frame.title = title }

  /** No status line: a notice goes to the face's tooltip for a while. */
  override fun notice(message: String) = SwingUtilities.invokeLater { face.toolTipText = message }

  override fun panelSizeDp(): Dimension = Dimension(sizePt, sizePt)

  override fun panelOnScreen(): Point? =
    if (!frame.isShowing) null
    else if (fullScreen) Point(frame.x + faceBox().x, frame.y + faceBox().y)
    else Point(frame.x, frame.y)

  /** The `desktop` command's `size`: the window across [widthDp] points. */
  override fun resizePanel(widthDp: Int, heightDp: Int) = SwingUtilities.invokeLater {
    applySize(widthDp, keepCentre = true)
  }

  override fun stats() = stats.snapshot()

  override fun screenState(state: String) {
    screen = state
    if (state == "on") ambientAsked = false
    SwingUtilities.invokeLater {
      ambientItem.isSelected = state != "on"
      face.repaint()
    }
  }

  override fun describe(): Map<String, Any> =
    mapOf(
      "deskClock" to true,
      "sizePt" to sizePt,
      "screen" to screen,
      "alwaysOnTop" to frame.isAlwaysOnTop,
      "shape" to
        when {
          fullScreen -> "fullScreen"
          translucent -> "translucent"
          shaped -> "shaped"
          else -> "square"
        },
      "ambientAfterS" to ambientAfterS,
      "hostLocked" to hostLocked,
      "tray" to (trayIcon != null),
    )

  // ---- size and place --------------------------------------------------------------------------

  /** Sizes the window [pt] points across; with [keepCentre], about its centre. */
  private fun applySize(pt: Int, keepCentre: Boolean) {
    if (fullScreen) return
    val size = pt.coerceIn(DeskClock.MIN_SIZE, DeskClock.MAX_SIZE)
    val centre = Point(frame.x + frame.width / 2, frame.y + frame.height / 2)
    sizePt = size
    frame.setSize(size, size)
    if (shaped) frame.shape = Ellipse2D.Double(0.0, 0.0, size.toDouble(), size.toDouble())
    if (keepCentre && frame.isShowing) frame.setLocation(centre.x - size / 2, centre.y - size / 2)
    rendered = null
    sizeItems[size]?.isSelected = true
    face.revalidate()
    face.repaint()
  }

  /** Where the face is drawn in the window, in points. */
  private fun faceBox(): java.awt.Rectangle {
    if (!fullScreen) return java.awt.Rectangle(0, 0, face.width, face.height)
    val side = (minOf(face.width, face.height) * FULL_SCREEN_FACE).roundToInt()
    return java.awt.Rectangle((face.width - side) / 2, (face.height - side) / 2, side, side)
  }

  // ---- ambient ---------------------------------------------------------------------------------

  private var startedAt = System.nanoTime()

  private fun pointerOverFace(): Boolean {
    if (!frame.isShowing) return false
    val p = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull() ?: return false
    val box = faceBox()
    val cx = frame.x + box.x + box.width / 2.0
    val cy = frame.y + box.y + box.height / 2.0
    return hypot(p.x - cx, p.y - cy) <= box.width / 2.0
  }

  private fun checkIdle() {
    if (closed) return
    if (!frame.isShowing || frame.extendedState and Frame.ICONIFIED != 0 || hostLocked) {
      toAmbient()
      return
    }
    if (fullScreen) {
      // A screensaver is looked at by nobody: the face goes to ambient after the timeout.
      if (ambientAfterS > 0 && secondsSince(startedAt) >= ambientAfterS) toAmbient()
      return
    }
    val over = pointerOverFace() || menu.isVisible
    if (over) {
      if (!holdAmbient) activity()
    } else {
      holdAmbient = false
      if (ambientAfterS > 0 && secondsSince(lastActivity) >= ambientAfterS) toAmbient()
    }
  }

  private fun secondsSince(nanos: Long) = (System.nanoTime() - nanos) / 1_000_000_000.0

  /** Someone is looking: awake, and the idle time starts again. */
  private fun activity() {
    lastActivity = System.nanoTime()
    if (screen != "on" || ambientAsked) {
      ambientAsked = false
      input.ambient(false)
    }
  }

  private fun toAmbient() {
    if (screen == "on" && !ambientAsked) {
      ambientAsked = true
      input.ambient(true)
    }
  }

  private val dozing: Boolean
    get() = ambientAsked || screen != "on"

  // ---- frames ----------------------------------------------------------------------------------

  private val lock = Any()
  private var latest: FrameReader.Frame? = null
  /** [latest] drawn at the window's size, in a disc: redrawn only when either changes. */
  private var rendered: BufferedImage? = null
  private var renderedFrom: FrameReader.Frame? = null
  private var lastTray = 0L

  private fun pollFrames() {
    FrameReader(frames).use { reader ->
      var idlePolls = 0
      while (!closed) {
        // A new image each frame, not a recycled one: the panel may still be drawing the last,
        // and a face draws a frame a second.
        val next = reader.read()
        if (next == null) {
          idlePolls++
          Thread.sleep(
            when {
              dozing -> DOZE_POLL_MS
              idlePolls < BUSY_POLLS -> BUSY_POLL_MS
              else -> IDLE_POLL_MS
            },
          )
          continue
        }
        idlePolls = 0
        synchronized(lock) { latest = next }
        face.repaint()
        updateTray(next.image)
      }
    }
  }

  private fun updateTray(image: BufferedImage) {
    val icon = trayIcon ?: return
    val now = System.nanoTime()
    if (now - lastTray < TRAY_UPDATE_NANOS) return
    lastTray = now
    val size = icon.size
    val small = disc(image, maxOf(size.width, 16), maxOf(size.height, 16))
    SwingUtilities.invokeLater { icon.image = small }
  }

  /** [image] scaled to [w] by [h] pixels and cut to a disc with an antialiased edge. */
  private fun disc(image: BufferedImage, w: Int, h: Int): BufferedImage {
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    val g = out.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.color = Color.WHITE
    g.fill(Ellipse2D.Double(0.0, 0.0, w.toDouble(), h.toDouble()))
    g.composite = AlphaComposite.SrcIn
    g.setRenderingHint(
      RenderingHints.KEY_INTERPOLATION,
      if (w < image.width / 2) RenderingHints.VALUE_INTERPOLATION_BICUBIC
      else RenderingHints.VALUE_INTERPOLATION_BILINEAR,
    )
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
    g.drawImage(image, 0, 0, w, h, null)
    g.dispose()
    return out
  }

  private inner class FacePanel : JComponent() {
    override fun getPreferredSize() = Dimension(sizePt, sizePt)

    override fun paintComponent(g: Graphics) {
      val g2 = g as Graphics2D
      val box = faceBox()
      if (isOpaque || fullScreen) {
        g2.color = Color.BLACK
        g2.fillRect(0, 0, width, height)
      } else {
        // A translucent window keeps what was painted: clear it first.
        g2.composite = AlphaComposite.Clear
        g2.fillRect(0, 0, width, height)
        g2.composite = AlphaComposite.SrcOver
      }
      val current = synchronized(lock) { latest } ?: return
      val s = scale
      val w = (box.width * s).roundToInt().coerceAtLeast(1)
      val h = (box.height * s).roundToInt().coerceAtLeast(1)
      val image =
        rendered?.takeIf { renderedFrom === current && it.width == w && it.height == h }
          ?: disc(current.image, w, h).also {
            rendered = it
            renderedFrom = current
          }
      g2.drawImage(image, box.x, box.y, box.width, box.height, null)
      stats.painted(current)
    }
  }

  // ---- input -----------------------------------------------------------------------------------

  private fun buildMenu() {
    val sizes = JMenu("Size")
    val group = ButtonGroup()
    for ((name, pt) in DeskClock.SIZES) {
      val item = JRadioButtonMenuItem(name.replaceFirstChar { it.uppercase() })
      item.isSelected = pt == sizePt
      item.addActionListener { applySize(pt, keepCentre = true) }
      group.add(item)
      sizes.add(item)
      sizeItems[pt] = item
    }
    menu.add(sizes)
    val style = JMenu("Style")
    menu.add(style)
    val complications = JMenu("Complications")
    menu.add(complications)
    val onTop = JCheckBoxMenuItem("Always on top")
    menu.addPopupMenuListener(
      object : javax.swing.event.PopupMenuListener {
        override fun popupMenuWillBecomeVisible(e: javax.swing.event.PopupMenuEvent) {
          onTop.isSelected = frame.isAlwaysOnTop
          fillStyle(style)
          fillComplications(complications)
        }

        override fun popupMenuWillBecomeInvisible(e: javax.swing.event.PopupMenuEvent) = Unit

        override fun popupMenuCanceled(e: javax.swing.event.PopupMenuEvent) = Unit
      },
    )
    onTop.addActionListener { frame.isAlwaysOnTop = onTop.isSelected }
    if (!fullScreen) menu.add(onTop)
    ambientItem.addActionListener {
      if (ambientItem.isSelected) {
        holdAmbient = true
        toAmbient()
      } else {
        holdAmbient = false
        activity()
      }
    }
    menu.add(ambientItem)
    menu.add(JMenuItem("Back to the face").apply { addActionListener { input.home() } })
    menu.addSeparator()
    menu.add(JMenuItem("Close").apply { addActionListener { input.closing() } })
  }

  /**
   * The "Complications" submenu: a submenu for each of the face's slots, with what it can show
   * ([DeskClockComplications.options]); the slot's choice is ticked.
   */
  private fun fillComplications(into: JMenu) {
    into.removeAll()
    val model = input.complications()
    val slots = model?.slots().orEmpty()
    into.isEnabled = slots.isNotEmpty()
    if (model == null || slots.isEmpty()) return
    for (slot in slots) {
      val title = "Slot ${slot.id}" + if (slot.where.isEmpty()) "" else " (${slot.where})"
      val sub = JMenu(title)
      val group = ButtonGroup()
      val chosen = model.choice(slot.id)
      for (option in model.options(slot)) {
        val item = JRadioButtonMenuItem(option.label)
        item.isSelected = option.value == chosen
        item.addActionListener { model.choose(slot.id, option.value) }
        group.add(item)
        sub.add(item)
      }
      into.add(sub)
    }
  }

  /**
   * The "Style" submenu: the face's flavors (Watch Face Format presets), then each of its settings:
   * a list as a submenu of options (a colour's with its swatch), an on/off as a check.
   */
  private fun fillStyle(into: JMenu) {
    into.removeAll()
    val model = input.style()
    val settings = model?.settings().orEmpty()
    val flavors = model?.flavors().orEmpty()
    into.isEnabled = settings.isNotEmpty() || flavors.isNotEmpty()
    if (model == null || !into.isEnabled) return
    if (flavors.isNotEmpty()) {
      val sub = JMenu("Flavor")
      val group = ButtonGroup()
      for (flavor in flavors) {
        val item = JRadioButtonMenuItem(flavor.name)
        item.isSelected = flavor.id == model.flavor()
        item.addActionListener { model.chooseFlavor(flavor.id) }
        group.add(item)
        sub.add(item)
      }
      into.add(sub)
      into.addSeparator()
    }
    for (setting in settings) {
      if (setting.kind == "BOOLEAN") {
        val on = DeskClockStyle.isOn(setting.value)
        into.add(
          JCheckBoxMenuItem(setting.name, on).apply {
            addActionListener { model.choose(setting.id, (!on).toString()) }
          },
        )
        continue
      }
      val sub = JMenu(setting.name)
      val group = ButtonGroup()
      for (option in setting.options) {
        val item = JRadioButtonMenuItem(option.name)
        item.isSelected = option.id == setting.value || option.name == setting.value
        swatch(option.colors)?.let { item.icon = it }
        item.addActionListener { model.choose(setting.id, option.id) }
        group.add(item)
        sub.add(item)
      }
      into.add(sub)
    }
    into.addSeparator()
    into.add(
      JMenuItem("Reset to the face's defaults").apply { addActionListener { model.reset() } },
    )
  }

  /** A colour option's swatch: its colours side by side, `#AARRGGBB` each. */
  private fun swatch(colors: List<String>): javax.swing.Icon? {
    val parsed = colors.mapNotNull { c ->
      c.removePrefix("#").toLongOrNull(16)?.let { Color(it.toInt(), true) }
    }
    if (parsed.isEmpty()) return null
    val size = 12
    val image = BufferedImage(size * parsed.size, size, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    parsed.forEachIndexed { i, color ->
      g.color = color
      g.fillRect(i * size, 0, size, size)
    }
    g.dispose()
    return javax.swing.ImageIcon(image)
  }

  private fun installInput() {
    buildMenu()
    val mouse =
      object : MouseAdapter() {
        var pressedOnScreen: Point? = null
        var windowAt: Point? = null
        var dragging = false

        override fun mousePressed(e: MouseEvent) {
          face.requestFocusInWindow()
          if (e.isPopupTrigger) {
            menu.show(face, e.x, e.y)
            return
          }
          if (e.button != MouseEvent.BUTTON1) return
          pressedOnScreen = e.locationOnScreen
          windowAt = frame.location
          dragging = false
        }

        override fun mouseDragged(e: MouseEvent) {
          val start = pressedOnScreen ?: return
          val dx = e.xOnScreen - start.x
          val dy = e.yOnScreen - start.y
          if (!dragging && abs(dx) + abs(dy) < DRAG_SLOP) return
          dragging = true
          if (fullScreen) return
          val at = windowAt ?: return
          frame.setLocation(at.x + dx, at.y + dy)
        }

        override fun mouseReleased(e: MouseEvent) {
          if (e.isPopupTrigger) {
            menu.show(face, e.x, e.y)
            return
          }
          if (e.button != MouseEvent.BUTTON1 || pressedOnScreen == null) return
          pressedOnScreen = null
          if (fullScreen) {
            input.closing()
            return
          }
          if (dragging) return
          val wasDozing = dozing
          holdAmbient = false
          activity()
          // A watch's first touch in ambient wakes it and goes no further.
          if (wasDozing) return
          devicePoint(e)?.let { (x, y) -> input.faceTap(x, y) }
        }

        override fun mouseMoved(e: MouseEvent) {
          if (fullScreen) {
            val start = fullScreenPointer ?: e.locationOnScreen.also { fullScreenPointer = it }
            if (
              secondsSince(startedAt) > SCREENSAVER_GRACE_S &&
                hypot(
                  (e.xOnScreen - start.x).toDouble(),
                  (e.yOnScreen - start.y).toDouble(),
                ) > SCREENSAVER_MOVE_PX
            ) {
              input.closing()
            }
            return
          }
          if (!holdAmbient) activity()
        }

        override fun mouseWheelMoved(e: MouseWheelEvent) {
          if (fullScreen) return
          val next = (sizePt * WHEEL_STEP.pow(-e.preciseWheelRotation)).roundToInt()
          applySize(next, keepCentre = true)
        }
      }
    face.addMouseListener(mouse)
    face.addMouseMotionListener(mouse)
    face.addMouseWheelListener(mouse)
    face.addKeyListener(
      object : KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
          if (fullScreen) {
            input.closing()
            return
          }
          when (e.keyCode) {
            KeyEvent.VK_ESCAPE -> input.home()
            KeyEvent.VK_A -> {
              holdAmbient = true
              toAmbient()
            }
            KeyEvent.VK_PLUS,
            KeyEvent.VK_EQUALS -> applySize((sizePt * WHEEL_STEP).roundToInt(), true)
            KeyEvent.VK_MINUS -> applySize((sizePt / WHEEL_STEP).roundToInt(), true)
          }
        }
      },
    )
    face.cursor = if (fullScreen) face.cursor else Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
  }

  private var fullScreenPointer: Point? = null

  /** [e] in the device's pixels, or null when it is off the face. */
  private fun devicePoint(e: MouseEvent): Pair<Int, Int>? {
    val current = synchronized(lock) { latest } ?: return null
    val box = faceBox()
    val fx = (e.x - box.x).toDouble() / box.width
    val fy = (e.y - box.y).toDouble() / box.height
    if (fx !in 0.0..1.0 || fy !in 0.0..1.0) return null
    return (fx * current.image.width).roundToInt() to (fy * current.image.height).roundToInt()
  }

  // ---- tray ------------------------------------------------------------------------------------

  private fun installTray() {
    if (!SystemTray.isSupported()) {
      System.err.println("android-simulator: this desktop has no system tray; --tray ignored")
      return
    }
    val popup = java.awt.PopupMenu()
    val showHide = java.awt.MenuItem("Hide the clock")
    showHide.addActionListener {
      frame.isVisible = !frame.isVisible
      showHide.label = if (frame.isVisible) "Hide the clock" else "Show the clock"
      if (frame.isVisible) activity() else toAmbient()
    }
    popup.add(showHide)
    popup.add(java.awt.MenuItem("Close").apply { addActionListener { input.closing() } })
    val size = SystemTray.getSystemTray().trayIconSize
    val icon =
      TrayIcon(BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_ARGB), frame.title)
    icon.isImageAutoSize = false
    icon.popupMenu = popup
    icon.addActionListener { showHide.actionListeners.forEach { it.actionPerformed(null) } }
    runCatching { SystemTray.getSystemTray().add(icon) }
      .onSuccess { trayIcon = icon }
      .onFailure { System.err.println("android-simulator: no tray icon: ${it.message}") }
  }

  /** Where the window was and how big, kept between launches. */
  @Serializable
  data class State(val x: Int, val y: Int, val sizePt: Int, val onTop: Boolean = true) {
    fun write(file: File?) {
      file ?: return
      runCatching {
        file.parentFile?.mkdirs()
        file.writeText(JSON.encodeToString(serializer(), this))
      }
    }

    companion object {
      private val JSON = Json { ignoreUnknownKeys = true }

      fun read(file: File?): State? =
        file
          ?.takeIf { it.isFile }
          ?.let { runCatching { JSON.decodeFromString(serializer(), it.readText()) }.getOrNull() }
    }
  }

  companion object {
    /** The wheel's step: a notch is a tenth larger or smaller. */
    private const val WHEEL_STEP = 1.1
    private const val DRAG_SLOP = 4
    private const val BUSY_POLL_MS = 4L
    private const val IDLE_POLL_MS = 16L
    /** In ambient the simulator draws once a second: four looks a second are enough. */
    private const val DOZE_POLL_MS = 250L
    private const val BUSY_POLLS = 60
    private const val TRAY_UPDATE_NANOS = 1_000_000_000L
    /** How much of the screen's shorter side the screensaver's face takes. */
    private const val FULL_SCREEN_FACE = 0.8
    /** A screensaver ignores the pointer for this long after it starts, and small movements. */
    private const val SCREENSAVER_GRACE_S = 1.5
    private const val SCREENSAVER_MOVE_PX = 12.0
  }
}
