package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.awt.AlphaComposite
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.Ellipse2D
import java.awt.image.BufferedImage
import java.io.File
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
 * The desk clock's Compose Multiplatform window: a watch face and nothing else, round, undecorated
 * and (by default) on top of other windows, dragged by the face and sized with the wheel or the
 * right-click menu.
 *
 * - **Shape.** With per-pixel translucency (most compositing desktops, macOS) the face is drawn
 *   into a disc with an antialiased edge on a transparent window; with only shaped windows, the
 *   window is cut to an ellipse ([Frame.setShape], a hard edge); with neither (X11 without a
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

  val frame: ComposeWindow = onEdt { ComposeWindow() }
  override val owner: Frame
    get() = frame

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

  private var faceBitmap by mutableStateOf<ImageBitmap?>(null)
  private var menuOpen by mutableStateOf(false)
  private var menuOffset by mutableStateOf(DpOffset.Zero)
  private var menuPage by mutableStateOf<MenuPage>(MenuPage.Root)
  private var onTopState by mutableStateOf(alwaysOnTop)
  private var ambientChecked by mutableStateOf(false)
  private var sizeState by mutableStateOf(initialSizePt)

  override val scale: Double
    get() = frame.graphicsConfiguration?.defaultTransform?.scaleX?.takeIf { it > 0 } ?: 1.0

  override val dpi: Int
    get() = (DesktopWindow.DEFAULT_DPI * scale).roundToInt()

  /** The face is made once for the watch's display; the window scales its frames. */
  override val resizesDevice: Boolean
    get() = false

  private var trayIcon: TrayIcon? = null
  private val idleTimer = Timer(1_000) { checkIdle() }

  private sealed interface MenuPage {
    data object Root : MenuPage

    data object Size : MenuPage

    data object Style : MenuPage

    data class StyleSetting(val id: String) : MenuPage

    data object Flavor : MenuPage

    data object Complications : MenuPage

    data class ComplicationSlot(val id: Int) : MenuPage
  }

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
    onEdt {
      frame.title = title
      frame.isUndecorated = true
      frame.isTransparent = translucent
      frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
      if (!translucent) frame.background = java.awt.Color.BLACK
      if (icons.isNotEmpty()) frame.iconImages = icons
      frame.addWindowListener(
        object : WindowAdapter() {
          override fun windowClosing(e: WindowEvent) = input.closing()

          override fun windowIconified(e: WindowEvent) = toAmbient()

          override fun windowDeiconified(e: WindowEvent) = activity()
        },
      )
      // Sized in points as a watch face is: the host's fractional scale stays out of it.
      frame.setContent { SimulatorDesktopTheme(scaled = false) { Content() } }
    }
  }

  override fun show() {
    SwingUtilities.invokeLater {
      val saved = if (fullScreen) null else State.read(stateFile)
      if (saved != null) {
        sizePt = saved.sizePt.coerceIn(DeskClock.MIN_SIZE, DeskClock.MAX_SIZE)
        sizeState = sizePt
      }
      val top = if (fullScreen) true else saved?.onTop ?: alwaysOnTop
      frame.isAlwaysOnTop = top
      onTopState = top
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
      if (fullScreen) startedAt = System.nanoTime()
      if (tray) installTray()
    }
    Thread(::pollFrames, "desk-clock-frames").apply {
      isDaemon = true
      start()
    }
    // Once a second: is anyone looking?
    idleTimer.start()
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
    idleTimer.stop()
    SwingUtilities.invokeLater {
      if (!fullScreen) State(frame.x, frame.y, sizePt, frame.isAlwaysOnTop).write(stateFile)
      trayIcon?.let { runCatching { SystemTray.getSystemTray().remove(it) } }
      frame.dispose()
    }
  }

  override fun setTitle(title: String) = SwingUtilities.invokeLater { frame.title = title }

  /** No status line on the desk clock. */
  override fun notice(message: String) = Unit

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
    SwingUtilities.invokeLater { ambientChecked = state != "on" }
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
    sizeState = size
    frame.setSize(size, size)
    if (shaped) frame.shape = Ellipse2D.Double(0.0, 0.0, size.toDouble(), size.toDouble())
    if (keepCentre && frame.isShowing) frame.setLocation(centre.x - size / 2, centre.y - size / 2)
  }

  /** Where the face is drawn in the window, in points. */
  private fun faceBox(): java.awt.Rectangle {
    val w = frame.width.coerceAtLeast(1)
    val h = frame.height.coerceAtLeast(1)
    if (!fullScreen) return java.awt.Rectangle(0, 0, w, h)
    val side = (minOf(w, h) * FULL_SCREEN_FACE).roundToInt()
    return java.awt.Rectangle((w - side) / 2, (h - side) / 2, side, side)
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
    val over = pointerOverFace() || menuOpen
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
  private var lastTray = 0L

  private fun pollFrames() {
    FrameReader(frames).use { reader ->
      var idlePolls = 0
      while (!closed) {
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
        val composeImage = next.image.toComposeImageBitmap()
        synchronized(lock) { latest = next }
        SwingUtilities.invokeLater {
          faceBitmap = composeImage
          stats.painted(next)
        }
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
    g.color = java.awt.Color.WHITE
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

  // ---- Compose UI ------------------------------------------------------------------------------

  private var fullScreenPointer: Point? = null

  @OptIn(ExperimentalComposeUiApi::class)
  @Composable
  private fun Content() {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    val bgColor = if (translucent) Color.Transparent else Color.Black

    Box(
      modifier =
        Modifier.fillMaxSize()
          .background(bgColor)
          .let {
            if (fullScreen) it
            else it.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)))
          }
          .focusRequester(focusRequester)
          .focusable()
          .onPreviewKeyEvent { keyEvent ->
            val awt = keyEvent.awtEventOrNull as? KeyEvent ?: return@onPreviewKeyEvent false
            if (awt.id != KeyEvent.KEY_PRESSED) return@onPreviewKeyEvent false
            if (fullScreen) {
              input.closing()
              return@onPreviewKeyEvent true
            }
            when (awt.keyCode) {
              KeyEvent.VK_ESCAPE -> {
                input.home()
                true
              }
              KeyEvent.VK_A -> {
                holdAmbient = true
                toAmbient()
                true
              }
              KeyEvent.VK_PLUS,
              KeyEvent.VK_EQUALS -> {
                applySize((sizePt * WHEEL_STEP).roundToInt(), true)
                true
              }
              KeyEvent.VK_MINUS -> {
                applySize((sizePt / WHEEL_STEP).roundToInt(), true)
                true
              }
              else -> false
            }
          }
          .pointerInput(Unit) {
            var pressedOnScreen: Point? = null
            var windowAt: Point? = null
            var dragging = false
            awaitPointerEventScope {
              while (true) {
                val event = awaitPointerEvent()
                val awt = event.awtEventOrNull
                when (event.type) {
                  PointerEventType.Press -> {
                    focusRequester.requestFocus()
                    val me = awt as? MouseEvent ?: continue
                    if (me.isPopupTrigger || me.button == MouseEvent.BUTTON3) {
                      menuPage = MenuPage.Root
                      menuOffset = DpOffset(me.x.dp, me.y.dp)
                      menuOpen = true
                      continue
                    }
                    if (me.button != MouseEvent.BUTTON1) continue
                    pressedOnScreen = me.locationOnScreen
                    windowAt = frame.location
                    dragging = false
                  }
                  PointerEventType.Move -> {
                    val me = awt as? MouseEvent ?: continue
                    val start = pressedOnScreen
                    if (start != null) {
                      val dx = me.xOnScreen - start.x
                      val dy = me.yOnScreen - start.y
                      if (!dragging && abs(dx) + abs(dy) < DRAG_SLOP) continue
                      dragging = true
                      if (!fullScreen) {
                        windowAt?.let { at -> frame.setLocation(at.x + dx, at.y + dy) }
                      }
                    } else if (fullScreen) {
                      val origin =
                        fullScreenPointer ?: me.locationOnScreen.also { fullScreenPointer = it }
                      if (
                        secondsSince(startedAt) > SCREENSAVER_GRACE_S &&
                          hypot(
                            (me.xOnScreen - origin.x).toDouble(),
                            (me.yOnScreen - origin.y).toDouble(),
                          ) > SCREENSAVER_MOVE_PX
                      ) {
                        input.closing()
                      }
                    } else {
                      if (!holdAmbient) activity()
                    }
                  }
                  PointerEventType.Release -> {
                    val me = awt as? MouseEvent ?: continue
                    if (me.isPopupTrigger) {
                      menuPage = MenuPage.Root
                      menuOffset = DpOffset(me.x.dp, me.y.dp)
                      menuOpen = true
                      continue
                    }
                    if (me.button != MouseEvent.BUTTON1 || pressedOnScreen == null) continue
                    pressedOnScreen = null
                    if (fullScreen) {
                      input.closing()
                      continue
                    }
                    if (dragging) continue
                    val wasDozing = dozing
                    holdAmbient = false
                    activity()
                    // A watch's first touch in ambient wakes it and goes no further.
                    if (wasDozing) continue
                    devicePoint(me)?.let { (x, y) -> input.faceTap(x, y) }
                  }
                  PointerEventType.Scroll -> {
                    if (fullScreen) continue
                    val we = awt as? MouseWheelEvent ?: continue
                    val next = (sizePt * WHEEL_STEP.pow(-we.preciseWheelRotation)).roundToInt()
                    applySize(next, keepCentre = true)
                  }
                }
              }
            }
          },
    ) {
      Canvas(modifier = Modifier.fillMaxSize()) {
        val current = faceBitmap ?: return@Canvas
        val side =
          if (fullScreen) minOf(size.width, size.height) * FULL_SCREEN_FACE.toFloat()
          else minOf(size.width, size.height)
        val left = (size.width - side) / 2f
        val top = (size.height - side) / 2f
        val clip = Path().apply { addOval(Rect(left, top, left + side, top + side)) }
        clipPath(clip) {
          drawImage(
            image = current,
            dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
            dstSize =
              IntSize(side.roundToInt().coerceAtLeast(1), side.roundToInt().coerceAtLeast(1)),
            filterQuality = FilterQuality.High,
          )
        }
      }

      ContextMenu()
    }
  }

  @Composable
  private fun ContextMenu() {
    DropdownMenu(
      expanded = menuOpen,
      onDismissRequest = { menuOpen = false },
      offset = menuOffset,
    ) {
      when (val page = menuPage) {
        MenuPage.Root -> {
          DropdownMenuItem(text = { Text("Size ▸") }, onClick = { menuPage = MenuPage.Size })
          val styleModel = input.style()
          val hasStyle =
            styleModel != null &&
              (styleModel.settings().isNotEmpty() || styleModel.flavors().isNotEmpty())
          DropdownMenuItem(
            text = { Text("Style ▸") },
            enabled = hasStyle,
            onClick = { menuPage = MenuPage.Style },
          )
          val compModel = input.complications()
          val hasComps = compModel != null && compModel.slots().isNotEmpty()
          DropdownMenuItem(
            text = { Text("Complications ▸") },
            enabled = hasComps,
            onClick = { menuPage = MenuPage.Complications },
          )
          if (!fullScreen) {
            DropdownMenuItem(
              text = { Text((if (onTopState) "✓ " else "   ") + "Always on top") },
              onClick = {
                val next = !onTopState
                onTopState = next
                frame.isAlwaysOnTop = next
                menuOpen = false
              },
            )
          }
          DropdownMenuItem(
            text = { Text((if (ambientChecked) "✓ " else "   ") + "Ambient now") },
            onClick = {
              val next = !ambientChecked
              ambientChecked = next
              if (next) {
                holdAmbient = true
                toAmbient()
              } else {
                holdAmbient = false
                activity()
              }
              menuOpen = false
            },
          )
          DropdownMenuItem(
            text = { Text("Back to the face") },
            onClick = {
              input.home()
              menuOpen = false
            },
          )
          HorizontalDivider()
          DropdownMenuItem(
            text = { Text("Close") },
            onClick = {
              menuOpen = false
              input.closing()
            },
          )
        }
        MenuPage.Size -> {
          DropdownMenuItem(text = { Text("◂ Back") }, onClick = { menuPage = MenuPage.Root })
          HorizontalDivider()
          for ((name, pt) in DeskClock.SIZES) {
            val label = name.replaceFirstChar { it.uppercase() }
            DropdownMenuItem(
              text = { Text((if (pt == sizeState) "● " else "   ") + label) },
              onClick = {
                applySize(pt, keepCentre = true)
                menuOpen = false
              },
            )
          }
        }
        MenuPage.Style -> {
          DropdownMenuItem(text = { Text("◂ Back") }, onClick = { menuPage = MenuPage.Root })
          HorizontalDivider()
          val model = input.style()
          if (model != null) {
            if (model.flavors().isNotEmpty()) {
              DropdownMenuItem(
                text = { Text("Flavor ▸") },
                onClick = { menuPage = MenuPage.Flavor },
              )
              HorizontalDivider()
            }
            for (setting in model.settings()) {
              if (setting.kind == "BOOLEAN") {
                val on = DeskClockStyle.isOn(setting.value)
                DropdownMenuItem(
                  text = { Text((if (on) "✓ " else "   ") + setting.name) },
                  onClick = {
                    model.choose(setting.id, (!on).toString())
                    menuOpen = false
                  },
                )
              } else {
                DropdownMenuItem(
                  text = { Text("${setting.name} ▸") },
                  onClick = { menuPage = MenuPage.StyleSetting(setting.id) },
                )
              }
            }
            HorizontalDivider()
            DropdownMenuItem(
              text = { Text("Reset to the face's defaults") },
              onClick = {
                model.reset()
                menuOpen = false
              },
            )
          }
        }
        MenuPage.Flavor -> {
          DropdownMenuItem(text = { Text("◂ Style") }, onClick = { menuPage = MenuPage.Style })
          HorizontalDivider()
          val model = input.style()
          if (model != null) {
            for (flavor in model.flavors()) {
              DropdownMenuItem(
                text = { Text((if (flavor.id == model.flavor()) "● " else "   ") + flavor.name) },
                onClick = {
                  model.chooseFlavor(flavor.id)
                  menuOpen = false
                },
              )
            }
          }
        }
        is MenuPage.StyleSetting -> {
          DropdownMenuItem(text = { Text("◂ Style") }, onClick = { menuPage = MenuPage.Style })
          HorizontalDivider()
          val model = input.style()
          val setting = model?.settings()?.firstOrNull { it.id == page.id }
          if (model != null && setting != null) {
            for (option in setting.options) {
              val selected = option.id == setting.value || option.name == setting.value
              DropdownMenuItem(
                text = {
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                  ) {
                    Text((if (selected) "● " else "   ") + option.name)
                    ColorSwatch(option.colors)
                  }
                },
                onClick = {
                  model.choose(setting.id, option.id)
                  menuOpen = false
                },
              )
            }
          }
        }
        MenuPage.Complications -> {
          DropdownMenuItem(text = { Text("◂ Back") }, onClick = { menuPage = MenuPage.Root })
          HorizontalDivider()
          val model = input.complications()
          if (model != null) {
            for (slot in model.slots()) {
              val title = "Slot ${slot.id}" + if (slot.where.isEmpty()) "" else " (${slot.where})"
              DropdownMenuItem(
                text = { Text("$title ▸") },
                onClick = { menuPage = MenuPage.ComplicationSlot(slot.id) },
              )
            }
          }
        }
        is MenuPage.ComplicationSlot -> {
          DropdownMenuItem(
            text = { Text("◂ Complications") },
            onClick = { menuPage = MenuPage.Complications },
          )
          HorizontalDivider()
          val model = input.complications()
          val slot = model?.slots()?.firstOrNull { it.id == page.id }
          if (model != null && slot != null) {
            val chosen = model.choice(slot.id)
            for (option in model.options(slot)) {
              DropdownMenuItem(
                text = { Text((if (option.value == chosen) "● " else "   ") + option.label) },
                onClick = {
                  model.choose(slot.id, option.value)
                  menuOpen = false
                },
              )
            }
          }
        }
      }
    }
  }

  @Composable
  private fun ColorSwatch(colors: List<String>) {
    val parsed = colors.mapNotNull { c ->
      c.removePrefix("#").toLongOrNull(16)?.let { Color(it.toInt()) }
    }
    if (parsed.isEmpty()) return
    Row(
      modifier =
        Modifier.border(
          0.5.dp,
          MaterialTheme.colorScheme.outline,
          RoundedCornerShape(2.dp),
        ),
    ) {
      for (color in parsed) {
        Box(modifier = Modifier.size(12.dp).background(color))
      }
    }
  }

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
