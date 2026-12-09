package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JCheckBoxMenuItem
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** What the window passes on: input in device pixels, resizes in dp, and the window's life. */
internal interface DesktopInput {
  fun touch(action: String, x: Int, y: Int)

  fun longPress(x: Int, y: Int)

  fun scroll(x: Int, y: Int, vscroll: Double, hscroll: Double)

  fun text(text: String)

  fun key(key: KeyMapping.Key)

  fun resize(widthDp: Int, heightDp: Int, dpi: Int)

  /** A stroke of AI glasses' touchpad ([GlassesInput]): a window onto the glasses' display. */
  fun touchpad(gesture: String) {}

  fun focusGained()

  /** A person changed a control panel's value ([ControlsWindow]): `controls` `set`. */
  fun control(panel: String, key: String, value: kotlinx.serialization.json.JsonPrimitive) {}

  /**
   * A control panel's own Remote Compose document (`controls` `document`), or null for the one the
   * window writes from its controls. Waits for the simulator's reply: never called on the EDT.
   */
  fun controlDocument(panel: String): ByteArray? = null

  /**
   * The app's log from index [since] of its [generation] (`logcat` `dump`), the last [tail] entries
   * of it, for the [LogcatWindow]; null when the simulator did not answer. Blocks: never called on
   * the EDT.
   */
  fun logcat(since: Int, tail: Int?, generation: Int?): kotlinx.serialization.json.JsonObject? =
    null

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

  /** The device's dark theme on ([on]) or off, as its Settings' Dark theme switch sets it. */
  fun nightMode(on: Boolean) {}

  /** The device's font size, as a multiple of the default ([scale] 1.0). */
  fun fontScale(scale: Double) {}

  /** A foldable's hinge to [value] (`open`, `half`, `close`), turned as a hand turns it. */
  fun fold(value: String) {}

  /** The device turned a quarter clockwise, as its `rotate` command turns it. */
  fun rotate() {}

  /**
   * Where "Continue in browser" goes: the simulator server this app came from (`remote local`, a
   * handoff), or null for an app run from a local APK, which the server does not have.
   */
  val browserOrigin: String?
    get() = null

  /** Hands this app's state to [browserOrigin] and opens it there, in a new session. */
  fun continueInBrowser() {}

  /**
   * Any simulator command (`{"cmd": …}`), for the window's menus and button strip: [done] gets its
   * answer, or null and the error, on any thread.
   */
  fun request(
    command: kotlinx.serialization.json.JsonObject,
    done: (kotlinx.serialization.json.JsonObject?, String?) -> Unit = { _, _ -> },
  ) = done(null, "not available here")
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

  /** The device's display settings as it reported them, for the window's menus to show. */
  fun displaySettings(night: Boolean, fontScale: Double) {}

  /** A foldable's hinge as the simulator reported it; null for a device without one. */
  fun hinge(state: Hinge?) {}

  /** Saves the frame on the screen as a PNG; null without one, or a window that does not. */
  fun saveScreenshot(): File? = null

  /** Starts recording the screen, returning the file it goes to; null where it cannot. */
  fun startRecording(): File? = null

  /** Stops recording, returning the finished file; null when nothing was recording. */
  fun stopRecording(): File? = null
}

/**
 * The desktop shell's Compose Multiplatform window: the app's frames, read from the simulator's
 * frame file ([frames], by [FrameReader]) and drawn one device pixel per screen pixel, so [scale]
 * is the host's own (2 on a Retina or 200% screen) and the device's density follows it ([dpi]).
 * Resizing the window resizes the device's display, once a drag has rested for
 * [RESIZE_DEBOUNCE_MS]; until the app redraws at the new size, the last frame stays where it was,
 * not stretched.
 *
 * Mouse and keys go to [input] in device pixels: the left button touches, the right one opens the
 * screen's menu (Back, Home, a screenshot; holding the left one down long presses, as a finger
 * does), the wheel scrolls under the pointer, typed characters are typed (`keyTyped`, so the host's
 * layout and input method decide what they are), and the keys [KeyMapping] maps are pressed. A
 * strip of the device's buttons runs down the right ([RAIL_WIDTH_DP]; View › Device buttons hides
 * it), and a status line along the bottom shows what the shell did for the app (a link opened, a
 * file saved) and, from the View menu, the frame rate.
 *
 * The App menu relaunches, recreates, kills (process death) or stops the app, opens a link in it
 * and sets its permissions and network; the Device menu presses the device's buttons, turns it and
 * changes its dark theme, font size, language and time zone; the Capture menu takes a screenshot
 * (saved, or copied to the clipboard) and records the screen ([ScreenRecording]). A rotation swaps
 * the window's width and height, which resizes the device as dragging would. Help lists the keys.
 *
 * The View menu's 3D device ([DeviceView3D]) shows the device's body in perspective with the frame
 * on its screen. There, dragging beside the body orbits it and the wheel zooms, a press on the
 * drawn screen is a touch where it lands on the device, and resizing the window resizes the
 * picture, not the device.
 */
internal class DesktopWindow(
  private val frames: File,
  title: String,
  initialWidthDp: Int,
  initialHeightDp: Int,
  private val input: DesktopInput,
  icons: List<java.awt.Image> = emptyList(),
  /**
   * The window is AI glasses' display (a Glimmer app's `--desktop`): a fixed size the window does
   * not change, no rotation, and the wheel and arrows stroke the touchpad ([GlassesInput]).
   */
  private val glasses: Boolean = false,
) : ShellWindow {
  val frame: ComposeWindow = onEdt { ComposeWindow() }
  override val owner: java.awt.Frame
    get() = frame

  private val controlPanels =
    ControlsWindow(
      frame,
      set = { id, key, value -> input.control(id, key, value) },
      document = input::controlDocument,
    )
  private val logcat = LogcatWindow(frame, input::logcat)
  private val stats = FrameStats()
  @Volatile private var closed = false
  @Volatile var showStats = false

  private var statusText by mutableStateOf(" ")
  private var displayBitmap by mutableStateOf<ImageBitmap?>(null)
  private var threeDBitmap by mutableStateOf<ImageBitmap?>(null)
  private var threeDOn by mutableStateOf(false)
  /** Whether the strip of device buttons shows; never on the glasses' fixed display. */
  private var railShown by mutableStateOf(!glasses)
  private var recordingOn by mutableStateOf(false)
  private var foldableOn by mutableStateOf(false)
  @Volatile private var canvasSizeDp = Dimension(initialWidthDp, initialHeightDp)

  /**
   * Host pixels per dp: the screen's scale factor, with the fraction of it Java leaves out on Linux
   * ([HostUiScale.extra]); a dp is [extra] window points.
   */
  override val scale: Double
    get() = transform * extra

  /** Host pixels per window point, as AWT applies it. */
  private val transform: Double
    get() = frame.graphicsConfiguration?.defaultTransform?.scaleX?.takeIf { it > 0 } ?: 1.0

  private val extra = HostUiScale.extra

  override val resizesDevice: Boolean
    get() = !glasses

  private val strokes = GlassesInput.Throttle()

  private val threeDItem = javax.swing.JCheckBoxMenuItem("3D device")
  private val view3d: DeviceView3D =
    DeviceView3D(
      panelSize = { canvasSizeDp },
      onRedraw = {
        val img = view3dImage()
        SwingUtilities.invokeLater {
          threeDBitmap = img
          threeDOn = view3d.on
        }
      },
      scale = { scale },
      frame = { copier ->
        synchronized(lock) { (pending ?: shown)?.let { copier(it.image) to frameVersion } }
      },
      notice = ::notice,
    )

  private fun view3dImage(): ImageBitmap? = view3d.image()?.toComposeImageBitmap()

  /** The device's density for this screen: 160 dpi a window point. */
  override val dpi: Int
    get() = (DEFAULT_DPI * scale).roundToInt()

  /** Where screenshots and recordings go; the host's pictures and videos folders by default. */
  var picturesDir: File = ScreenCapture.picturesDir()
  var videosDir: File = ScreenCapture.videosDir()

  @Volatile private var recording: ScreenRecording? = null
  private val recordItem = javax.swing.JMenuItem("Record video")
  private val nightItem = javax.swing.JCheckBoxMenuItem("Dark theme")
  private val fontGroup = javax.swing.ButtonGroup()
  private val fontItems = LinkedHashMap<Double, javax.swing.JRadioButtonMenuItem>()
  private val foldMenu = javax.swing.JMenu("Fold").apply { isEnabled = false }

  /**
   * Whether the device is a foldable: its screens are its own, so the window follows the device's
   * size ([followFrame]) rather than setting it, and turning it is the device's `rotate`.
   */
  @Volatile private var foldable = false

  /** The last frame's size, for [followFrame]. */
  private var frameSize: Dimension? = null
  private val recordingTimer =
    Timer(500) {
      recording
        ?.takeUnless { noticeTimer.isRunning }
        ?.let {
          val s = it.elapsedMs / 1000
          statusText =
            "● Recording %d:%02d · %s".format(s / 60, s % 60, it.format.extension.uppercase())
        }
    }

  private val resizeDebounce =
    Timer(RESIZE_DEBOUNCE_MS) {
        val size = canvasSizeDp
        if (size.width > 0 && size.height > 0) input.resize(size.width, size.height, dpi)
      }
      .apply { isRepeats = false }

  init {
    onEdt {
      frame.title = title
      frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
      frame.contentPane.preferredSize =
        Dimension(
          ((initialWidthDp + railWidthDp()) * extra).roundToInt(),
          ((initialHeightDp + STATUS_HEIGHT_DP) * extra).roundToInt(),
        )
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
      if (glasses) frame.isResizable = false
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
      frame.setContent { SimulatorDesktopTheme { Content() } }
    }
  }

  override fun show() {
    SwingUtilities.invokeLater {
      fitToScreen()
      sizeComposeWindowContent(
        frame,
        canvasSizeDp.width + railWidthDp(),
        canvasSizeDp.height + STATUS_HEIGHT_DP,
      )
      frame.setLocationRelativeTo(null)
      val placed = frame.location
      frame.isVisible = true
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
    resizeDebounce.stop()
    view3d.stop()
    stopRecording()
    controlPanels.close()
    logcat.close()
    SwingUtilities.invokeLater { frame.dispose() }
  }

  override fun setTitle(title: String) = SwingUtilities.invokeLater { frame.title = title }

  override fun controls(panel: kotlinx.serialization.json.JsonObject) = controlPanels.update(panel)

  /** A message for the status line, shown for a few seconds. */
  override fun notice(message: String) = SwingUtilities.invokeLater {
    statusText = message
    noticeTimer.restart()
  }

  /** The panel's size in window points, which is the device's in dp. */
  override fun panelSizeDp(): Dimension = canvasSizeDp

  /** Where the panel's top-left corner is on the screen, in window points; null while hidden. */
  override fun panelOnScreen(): java.awt.Point? = onEdt {
    if (!frame.isShowing) return@onEdt null
    val content = frame.contentPane
    val offset = SwingUtilities.convertPoint(content, 0, 0, frame)
    java.awt.Point(frame.x + offset.x, frame.y + offset.y)
  }

  /** Sizes the window so the panel, and so the device, is [widthDp] by [heightDp]. */
  override fun resizePanel(widthDp: Int, heightDp: Int) = SwingUtilities.invokeLater {
    canvasSizeDp = Dimension(widthDp, heightDp)
    sizeComposeWindowContent(frame, widthDp + railWidthDp(), heightDp + STATUS_HEIGHT_DP)
    // Grown past the screen's edge: back onto it, title bar first.
    val screen = frame.graphicsConfiguration.bounds
    val x = frame.x.coerceAtMost(screen.x + screen.width - frame.width).coerceAtLeast(screen.x)
    val y = frame.y.coerceAtMost(screen.y + screen.height - frame.height).coerceAtLeast(screen.y)
    frame.setLocation(x, y)
  }

  override fun stats() = stats.snapshot()

  /**
   * Shrinks the device, keeping its shape, when the window it asks for is taller or wider than the
   * screen's usable area: at a fractional scale a dp takes more than a point, so a phone that fits
   * at 100% may not at 150%. Before the window first shows; the device takes the new size.
   */
  private fun fitToScreen() {
    if (!resizesDevice) return
    val config = frame.graphicsConfiguration ?: return
    val bounds = config.bounds
    val insets = Toolkit.getDefaultToolkit().getScreenInsets(config)
    val frameInsets = frame.insets
    val menuH = frame.jMenuBar?.preferredSize?.height ?: 0
    val size = canvasSizeDp
    val fitted =
      fitDp(
        size.width,
        size.height,
        availableWidthPt =
          bounds.width - insets.left - insets.right - frameInsets.left - frameInsets.right,
        availableHeightPt =
          bounds.height - insets.top - insets.bottom - frameInsets.top - frameInsets.bottom - menuH,
        railDp = railWidthDp(),
        statusDp = STATUS_HEIGHT_DP,
        extra = extra,
      ) ?: return
    canvasSizeDp = fitted
    input.resize(fitted.width, fitted.height, dpi)
  }

  /** The button strip's width beside the device, in window points; 0 while it is hidden. */
  private fun railWidthDp() = if (railShown) RAIL_WIDTH_DP else 0

  override fun describe(): Map<String, Any> = view3d.describe()

  private val noticeTimer =
    Timer(NOTICE_MS) { statusText = if (showStats) stats.line() else " " }
      .apply { isRepeats = false }

  // ---- Compose UI ------------------------------------------------------------------------------

  @OptIn(ExperimentalComposeUiApi::class)
  @Composable
  private fun Content() {
    val focusRequester = remember { FocusRequester() }
    val shortcutMask = remember { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Column(modifier = Modifier.fillMaxSize()) {
      Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
        Box(
          modifier =
            Modifier.weight(1f)
              .fillMaxHeight()
              .background(Color.White)
              .focusRequester(focusRequester)
              .focusable()
              .onSizeChanged { size ->
                val s = scale
                val wDp = (size.width / s).roundToInt()
                val hDp = (size.height / s).roundToInt()
                if (wDp > 0 && hDp > 0) {
                  val changed = canvasSizeDp.width != wDp || canvasSizeDp.height != hDp
                  canvasSizeDp = Dimension(wDp, hDp)
                  if (changed) {
                    if (view3d.on) view3d.request()
                    else if (!glasses && frame.isShowing) resizeDebounce.restart()
                  }
                }
              }
              .onPreviewKeyEvent { keyEvent ->
                val awt = keyEvent.awtEventOrNull as? KeyEvent ?: return@onPreviewKeyEvent false
                when (awt.id) {
                  KeyEvent.KEY_PRESSED -> {
                    if (glasses) {
                      GlassesInput.gestureForKey(awt.keyCode, awt.modifiersEx)?.let {
                        // A held key repeats faster than a stroke plays: at most one per stroke.
                        if (strokes.pass()) input.touchpad(it)
                        return@onPreviewKeyEvent true
                      }
                    }
                    val shortcut = awt.modifiersEx and shortcutMask != 0
                    KeyMapping.key(awt.keyCode, shortcut, awt.isShiftDown)?.let {
                      input.key(it)
                      return@onPreviewKeyEvent true
                    }
                    false
                  }
                  KeyEvent.KEY_TYPED -> {
                    if (
                      glasses && (awt.keyChar == ' ' || awt.keyChar == '\n') && awt.modifiersEx == 0
                    ) {
                      return@onPreviewKeyEvent true
                    }
                    val modifiers = awt.modifiersEx and (shortcutMask or InputEvent.ALT_DOWN_MASK)
                    if (modifiers != 0 && awt.modifiersEx and InputEvent.ALT_GRAPH_DOWN_MASK == 0) {
                      return@onPreviewKeyEvent false
                    }
                    if (KeyMapping.typeable(awt.keyChar)) {
                      input.text(awt.keyChar.toString())
                      return@onPreviewKeyEvent true
                    }
                    false
                  }
                  else -> false
                }
              }
              .pointerInput(Unit) {
                var down = false
                var orbiting = false
                var lastX = 0
                var lastY = 0
                var last: Pair<Int, Int> = 0 to 0
                awaitPointerEventScope {
                  while (true) {
                    val event = awaitPointerEvent()
                    val awt = event.awtEventOrNull
                    when (event.type) {
                      PointerEventType.Press -> {
                        focusRequester.requestFocus()
                        val me = awt as? MouseEvent ?: continue
                        val point = landing(me)
                        when (me.button) {
                          MouseEvent.BUTTON1 -> {
                            if (point == null) {
                              orbiting = view3d.on
                              lastX = me.x
                              lastY = me.y
                            } else {
                              down = true
                              last = point
                              input.touch("down", point.first, point.second)
                            }
                          }
                          MouseEvent.BUTTON3 -> if (point != null) screenMenu(me)
                          4 -> input.key(KeyMapping.Key("BACK"))
                        }
                      }
                      PointerEventType.Move -> {
                        val me = awt as? MouseEvent ?: continue
                        if (orbiting) {
                          view3d.turn(me.x - lastX, me.y - lastY)
                          lastX = me.x
                          lastY = me.y
                        } else if (down) {
                          val (x, y) = (landing(me) ?: last).also { last = it }
                          input.touch("move", x, y)
                        }
                      }
                      PointerEventType.Release -> {
                        val me = awt as? MouseEvent ?: continue
                        if (me.button != MouseEvent.BUTTON1) continue
                        orbiting = false
                        if (!down) continue
                        down = false
                        val (x, y) = landing(me) ?: last
                        input.touch("up", x, y)
                      }
                      PointerEventType.Scroll -> {
                        val we = awt as? MouseWheelEvent ?: continue
                        if (glasses) {
                          val gesture = GlassesInput.gestureForWheel(we.wheelRotation) ?: continue
                          if (strokes.pass()) input.touchpad(gesture)
                          continue
                        }
                        val (x, y) =
                          landing(we)
                            ?: run {
                              view3d.zoom(-we.preciseWheelRotation)
                              continue
                            }
                        val notches = -we.preciseWheelRotation
                        if (we.isShiftDown) input.scroll(x, y, 0.0, notches)
                        else input.scroll(x, y, notches, 0.0)
                      }
                    }
                  }
                }
              },
        ) {
          Canvas(modifier = Modifier.fillMaxSize()) {
            val s = scale
            if (threeDOn) {
              val bmp = threeDBitmap
              if (bmp != null) {
                val r = view3d.renderScale()
                val dst =
                  IntSize(
                    (bmp.width * density / r).roundToInt().coerceAtLeast(1),
                    (bmp.height * density / r).roundToInt().coerceAtLeast(1),
                  )
                drawImage(image = bmp, dstSize = dst, filterQuality = FilterQuality.Medium)
              }
            } else {
              val bmp = displayBitmap
              if (bmp != null) {
                val dst =
                  IntSize(
                    (bmp.width * density / s).roundToInt().coerceAtLeast(1),
                    (bmp.height * density / s).roundToInt().coerceAtLeast(1),
                  )
                drawImage(image = bmp, dstSize = dst, filterQuality = FilterQuality.Medium)
              }
            }
          }
        }
        if (railShown) Rail()
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
      Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth().height(STATUS_HEIGHT_DP.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = statusText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }

  /** One of the strip's buttons: [icon] is SVG path data on a 20-point grid, drawn as a line. */
  private class RailButton(val label: String, val icon: String, val action: () -> Unit)

  /** The strip's buttons, top to bottom; null is a divider between groups. */
  private fun railButtons(): List<RailButton?> = buildList {
    add(RailButton("Power", ICON_POWER) { press("POWER") })
    add(RailButton("Volume up", ICON_VOL_UP) { press("VOLUME_UP") })
    add(RailButton("Volume down", ICON_VOL_DOWN) { press("VOLUME_DOWN") })
    add(null)
    add(RailButton("Back (Esc)", ICON_BACK) { input.key(KeyMapping.Key("BACK")) })
    add(RailButton("Home", ICON_HOME) { goHome() })
    add(RailButton("Recent apps", ICON_RECENTS) { press("APP_SWITCH") })
    add(null)
    add(RailButton("Rotate (${keyText(shortcut(KeyEvent.VK_O))})", ICON_ROTATE) { rotate() })
    if (foldableOn) add(RailButton("Fold or unfold", ICON_FOLD) { foldNext() })
    add(null)
    add(
      RailButton("Screenshot (${keyText(shortcut(KeyEvent.VK_S))})", ICON_CAMERA) { screenshot() },
    )
    add(
      RailButton(
        if (recordingOn) "Stop recording" else "Record video (${keyText(shortcut(KeyEvent.VK_R))})",
        if (recordingOn) ICON_STOP else ICON_RECORD,
      ) {
        Thread({ toggleRecording() }, "desktop-record").start()
      },
    )
    add(RailButton("More…", ICON_MORE) { atPointer(moreMenu()) })
  }

  /** Shows [menu] where the pointer is: a click on the strip carries no AWT position. */
  private fun atPointer(menu: JPopupMenu) {
    val root = frame.rootPane
    val at = java.awt.MouseInfo.getPointerInfo()?.location ?: return
    SwingUtilities.convertPointFromScreen(at, root)
    menu.show(root, at.x, at.y)
  }

  @OptIn(ExperimentalFoundationApi::class)
  @Composable
  private fun Rail() {
    val outline = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    Row(modifier = Modifier.fillMaxHeight().width(RAIL_WIDTH_DP.dp)) {
      Box(Modifier.fillMaxHeight().width(1.dp).background(outline))
      Column(
        modifier =
          Modifier.fillMaxHeight()
            .weight(1f)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        val tint = MaterialTheme.colorScheme.onSurfaceVariant
        val danger = MaterialTheme.colorScheme.error
        for (button in railButtons()) {
          if (button == null) {
            Box(Modifier.padding(vertical = 3.dp).width(22.dp).height(1.dp).background(outline))
            continue
          }
          TooltipArea(
            tooltip = {
              Surface(
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.inverseSurface,
              ) {
                Text(
                  button.label,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.inverseOnSurface,
                )
              }
            },
            tooltipPlacement =
              TooltipPlacement.ComponentRect(
                anchor = Alignment.CenterStart,
                alignment = Alignment.CenterStart,
                offset = DpOffset((-4).dp, 0.dp),
              ),
          ) {
            val path = remember(button.icon) { PathParser().parsePathString(button.icon).toPath() }
            val color = if (button.icon == ICON_STOP) danger else tint
            Box(
              modifier =
                Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).clickable { button.action() },
              contentAlignment = Alignment.Center,
            ) {
              Canvas(Modifier.size(20.dp)) {
                scale(size.width / 20f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
                  drawPath(
                    path,
                    color,
                    style = Stroke(width = 1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                  )
                }
              }
            }
          }
        }
      }
    }
  }

  // ---- the device's buttons, the app's lifecycle and settings ----------------------------------

  private fun press(key: String) = input.key(KeyMapping.Key(key))

  private fun goHome() = run("Home", command("home"))

  private var foldIndex = 0

  /** The hinge's next position: open flat, half open, closed, and round again. */
  private fun foldNext() {
    foldIndex = (foldIndex + 1) % FOLDS.size
    input.fold(FOLDS[foldIndex])
  }

  private var shadeOpen = false

  private fun toggleShade() {
    shadeOpen = !shadeOpen
    run(
      "Notification shade",
      command("notifications") { put("op", if (shadeOpen) "open" else "close") },
    )
  }

  private fun command(name: String, args: JsonObjectBuilder.() -> Unit = {}): JsonObject =
    buildJsonObject {
      put("cmd", name)
      args()
    }

  /** Sends [command]; the status line says [done] when it went, or why [what] failed. */
  private fun run(what: String, command: JsonObject, done: String? = null) =
    input.request(command) { _, error ->
      when {
        error != null -> notice("$what: $error")
        done != null -> notice(done)
      }
    }

  /** Asks for a line of text in a dialog over the window; null when cancelled or left blank. */
  private fun ask(title: String, message: String, initial: String = ""): String? =
    (JOptionPane.showInputDialog(
        frame,
        message,
        title,
        JOptionPane.PLAIN_MESSAGE,
        null,
        null,
        initial,
      ) as? String)
      ?.trim()
      ?.takeIf { it.isNotEmpty() }

  private fun openLink() {
    val url = ask("Open a link", "A link for the app to open (an ACTION_VIEW intent):") ?: return
    run(
      "Open link",
      command("startActivity") {
        putJsonObject("intent") {
          put("action", "android.intent.action.VIEW")
          put("data", url)
        }
      },
      "Opened $url",
    )
  }

  private fun clearData() {
    val sure =
      JOptionPane.showConfirmDialog(
        frame,
        "Clear the app's data? Its files, databases and preferences are deleted, as Settings › Clear storage does.",
        "Clear data",
        JOptionPane.OK_CANCEL_OPTION,
        JOptionPane.WARNING_MESSAGE,
      )
    if (sure == JOptionPane.OK_OPTION)
      run("Clear data", command("clearData"), "Cleared the app's data")
  }

  private fun item(
    label: String,
    accelerator: javax.swing.KeyStroke? = null,
    tip: String? = null,
    action: () -> Unit,
  ) =
    JMenuItem(label).apply {
      this.accelerator = accelerator
      toolTipText = tip
      addActionListener { action() }
    }

  /** The screen's menu, at [e]. */
  private fun screenMenu(e: MouseEvent) {
    val menu = JPopupMenu().apply { isLightWeightPopupEnabled = false }
    menu.add(item("Back") { input.key(KeyMapping.Key("BACK")) })
    menu.add(item("Home") { goHome() })
    menu.add(item("Recent apps") { press("APP_SWITCH") })
    if (!glasses) menu.add(item("Rotate") { rotate() })
    if (foldableOn) menu.add(item("Fold or unfold") { foldNext() })
    menu.add(item("Notification shade") { toggleShade() })
    menu.addSeparator()
    menu.add(item("Copy screenshot") { copyScreenshot() })
    menu.add(item("Save screenshot") { screenshot() })
    menu.addSeparator()
    menu.add(
      JCheckBoxMenuItem("Dark theme", nightItem.isSelected).apply {
        addActionListener {
          nightItem.isSelected = isSelected
          input.nightMode(isSelected)
        }
      },
    )
    menu.show(e.component, e.x, e.y)
  }

  /** The strip's More menu: what the strip has no room for. */
  private fun moreMenu() =
    JPopupMenu().apply {
      isLightWeightPopupEnabled = false
      add(item("Copy screenshot") { copyScreenshot() })
      add(item("Notification shade") { toggleShade() })
      add(item("Open a link…") { openLink() })
      if (input.browserOrigin != null) add(continueItem())
      addSeparator()
      add(item("Relaunch the app") { run("Relaunch", command("launch"), "Relaunched") })
      add(item("Process death") { processDeath() })
      addSeparator()
      add(item("Controls") { controlPanels.toggle() })
      add(item("Logcat") { logcat.toggle() })
      add(item("Keyboard shortcuts") { shortcutsHelp() })
    }

  private fun processDeath() =
    run("Process death", command("kill"), "The process died and came back with its saved state")

  // ---- screenshots, recordings and display settings --------------------------------------------

  /** The frame on the screen now, copied; null before the first. */
  fun currentFrame(): BufferedImage? =
    synchronized(lock) { (pending ?: shown)?.image?.let(ScreenCapture::copy) }

  /** Saves the frame on the screen as a PNG and returns the file; null before the first frame. */
  override fun saveScreenshot(): File? {
    val image = currentFrame() ?: return null
    return ScreenCapture.savePng(image, picturesDir, frame.title)
  }

  private fun screenshot() {
    runCatching { saveScreenshot() }
      .onSuccess {
        notice(if (it == null) "Nothing on the screen yet" else "Saved screenshot to ${it.path}")
      }
      .onFailure { notice("Could not save the screenshot: ${it.message}") }
  }

  private fun copyScreenshot() {
    val image = currentFrame() ?: return notice("Nothing on the screen yet")
    runCatching {
      Toolkit.getDefaultToolkit()
        .systemClipboard
        .setContents(ScreenCapture.ImageSelection(image), null)
    }
      .onSuccess { notice("Copied the screen to the clipboard") }
      .onFailure { notice("Could not copy the screen: ${it.message}") }
  }

  /** Starts recording, or stops and saves the recording under way. */
  fun toggleRecording() {
    if (recording != null) stopRecording() else startRecording()
  }

  /** Starts recording into [videosDir] and returns the file it will be; null when it cannot. */
  @Synchronized
  override fun startRecording(): File? {
    recording?.let {
      return it.file
    }
    val first =
      currentFrame()
        ?: run {
          notice("Nothing on the screen yet")
          return null
        }
    val started = runCatching {
      ScreenRecording.start(videosDir, frame.title, first)
    }
      .getOrElse {
        notice("Could not start recording: ${it.message}")
        return null
      }
    recording = started
    SwingUtilities.invokeLater {
      recordingOn = true
      recordItem.text = "Stop recording"
      recordingTimer.restart()
    }
    return started.file
  }

  /** Stops the recording under way and returns its file; null when none was, or it failed. */
  @Synchronized
  override fun stopRecording(): File? {
    val it = recording ?: return null
    recording = null
    SwingUtilities.invokeLater {
      recordingOn = false
      recordItem.text = "Record video"
      recordingTimer.stop()
    }
    return runCatching { it.stop() }
      .onSuccess { file -> notice("Saved recording to ${file.path}") }
      .onFailure { e -> notice("Could not save the recording: ${e.message}") }
      .getOrNull()
  }

  override fun displaySettings(night: Boolean, fontScale: Double) = SwingUtilities.invokeLater {
    nightItem.isSelected = night
    val nearest = FONT_SCALES.minBy { kotlin.math.abs(it.first - fontScale) }.first
    fontItems[nearest]?.isSelected = true
  }

  override fun hinge(state: Hinge?) {
    val became = state != null && !foldable
    foldable = state != null
    view3d.hinge(state)
    SwingUtilities.invokeLater {
      foldMenu.isEnabled = state != null
      foldableOn = state != null
      // A frame may have come before the device said it folds: the window takes its size now.
      val frame = frameSize
      if (became && frame != null) {
        frameSize = null
        followFrame(frame.width, frame.height)
      }
    }
  }

  /**
   * A foldable's window takes the size of the screen it is on, as that changes (folded, opened,
   * turned): the flat view shows the frame at its own size.
   */
  private fun followFrame(width: Int, height: Int) {
    val size = Dimension(width, height)
    if (size == frameSize) return
    frameSize = size
    if (!foldable || view3d.on) return
    val s = scale
    resizePanel((width / s).roundToInt(), (height / s).roundToInt())
  }

  private fun rotate() {
    if (foldable) {
      // Its screens are the device's own: the device turns, and the window follows.
      input.rotate()
      return
    }
    if (view3d.on) {
      // The window keeps its size: the device turns inside the 3D view.
      val image = synchronized(lock) { (pending ?: shown)?.image } ?: return
      val s = scale
      input.resize((image.height / s).roundToInt(), (image.width / s).roundToInt(), dpi)
      return
    }
    val size = canvasSizeDp
    if (size.width > 0 && size.height > 0) resizePanel(size.height, size.width)
  }

  private fun shortcut(key: Int, shift: Boolean = true) =
    javax.swing.KeyStroke.getKeyStroke(
      key,
      Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx or
        (if (shift) InputEvent.SHIFT_DOWN_MASK else 0),
    )

  /** How [stroke] reads in a menu or tooltip: ⌘⇧S on macOS, Ctrl+Shift+S elsewhere. */
  private fun keyText(stroke: javax.swing.KeyStroke): String {
    val mods = InputEvent.getModifiersExText(stroke.modifiers)
    val key = KeyEvent.getKeyText(stroke.keyCode)
    return if (mods.isEmpty()) key else if (IS_MAC) "$mods$key" else "$mods+$key"
  }

  private fun continueItem() =
    item(
        "Continue in browser…",
        tip =
          input.browserOrigin?.let { "Saves the app's data and screen, and resumes it on $it" }
            ?: "Only for an app run from a simulator server (android-simulator remote local)",
      ) {
        input.continueInBrowser()
      }
      .apply { isEnabled = input.browserOrigin != null }

  private fun appMenu() =
    JMenu("App").apply {
      add(
        item("Relaunch", tip = "Starts the app's launcher activity again") {
          run("Relaunch", command("launch"), "Relaunched")
        },
      )
      add(
        item("Open a link…", tip = "An ACTION_VIEW intent, as tapping a link does") { openLink() },
      )
      add(continueItem())
      addSeparator()
      add(
        item("Recreate activity", tip = "As a configuration change does: saved state survives") {
          run("Recreate", command("recreate"), "Recreated the activity")
        },
      )
      add(
        item("Process death", tip = "Kills the process and restores the task, as Android does") {
          processDeath()
        },
      )
      add(item("Force stop") { run("Force stop", command("forceStop"), "Stopped the app") })
      add(item("Clear data…") { clearData() })
      addSeparator()
      add(
        JMenu("Permissions").apply {
          for ((policy, label) in
            listOf("ask" to "Ask each time", "grant" to "Allow all", "deny" to "Deny all")) {
            add(
              item(label) {
                run(
                  "Permissions",
                  command("permissions") { put("policy", policy) },
                  "Permissions: $label",
                )
              },
            )
          }
          addSeparator()
          add(
            item("Reset") {
              run("Permissions", command("permissions") { put("reset", true) }, "Permissions reset")
            },
          )
        },
      )
      add(
        JMenu("Network").apply {
          val group = javax.swing.ButtonGroup()
          for ((mode, label) in NETWORKS) {
            val radio =
              JRadioButtonMenuItem(label, mode == "wifi").apply {
                addActionListener {
                  run("Network", command("network") { put("mode", mode) }, "Network: $label")
                }
              }
            group.add(radio)
            add(radio)
          }
          addSeparator()
          // Airplane mode is the radios, not a network: its own switch, over whichever mode.
          add(
            JCheckBoxMenuItem("Airplane mode").apply {
              addActionListener {
                val on = isSelected
                run(
                  "Network",
                  command("network") { put("airplane", on) },
                  "Airplane mode ${if (on) "on" else "off"}",
                )
              }
            },
          )
        },
      )
    }

  private fun deviceMenu() =
    JMenu("Device").apply {
      if (!glasses) {
        add(item("Power") { press("POWER") })
        add(item("Volume up") { press("VOLUME_UP") })
        add(item("Volume down") { press("VOLUME_DOWN") })
        addSeparator()
      }
      add(item("Back", tip = "Esc does the same") { input.key(KeyMapping.Key("BACK")) })
      add(item("Home") { goHome() })
      add(item("Recent apps") { press("APP_SWITCH") })
      add(item("Notification shade") { toggleShade() })
      addSeparator()
      // The glasses' display has one orientation.
      if (!glasses) {
        add(item("Rotate", shortcut(KeyEvent.VK_O)) { rotate() })
        add(
          foldMenu.apply {
            toolTipText = "A foldable's hinge, turned as a hand turns it"
            add(item("Open flat", shortcut(KeyEvent.VK_U)) { input.fold("open") })
            add(item("Half open", shortcut(KeyEvent.VK_H)) { input.fold("half") })
            add(item("Close", shortcut(KeyEvent.VK_F)) { input.fold("close") })
          },
        )
        addSeparator()
      }
      add(nightItem.apply { addActionListener { input.nightMode(isSelected) } })
      add(
        JMenu("Font size").apply {
          for ((scale, label) in FONT_SCALES) {
            val item =
              JRadioButtonMenuItem(label).apply {
                isSelected = scale == 1.0
                addActionListener { input.fontScale(scale) }
              }
            fontGroup.add(item)
            fontItems[scale] = item
            add(item)
          }
        },
      )
      add(
        item("Language…", tip = "A locale qualifier, as en-rGB, fr-rFR or ar") {
          val value =
            ask("Language", "The device's language, as a resource qualifier (en-rGB, ja-rJP, ar):")
              ?: return@item
          run("Language", command("qualifiers") { put("value", value) }, "Language: $value")
        },
      )
      add(
        item("Time zone…") {
          val value =
            ask("Time zone", "An IANA time zone, as Europe/London or Asia/Tokyo:", "UTC")
              ?: return@item
          run("Time zone", command("timezone") { put("value", value) }, "Time zone: $value")
        },
      )
    }

  private fun captureMenu() =
    JMenu("Capture").apply {
      add(item("Save screenshot", shortcut(KeyEvent.VK_S)) { screenshot() })
      add(item("Copy screenshot", shortcut(KeyEvent.VK_C)) { copyScreenshot() })
      add(
        recordItem.apply {
          accelerator = shortcut(KeyEvent.VK_R)
          addActionListener { Thread({ toggleRecording() }, "desktop-record").start() }
        },
      )
      addSeparator()
      add(item("Open screenshots folder") { openFolder(picturesDir, "Screenshots") })
      add(item("Open recordings folder") { openFolder(videosDir, "Recordings") })
    }

  private fun openFolder(dir: File, what: String) {
    runCatching {
      dir.mkdirs()
      java.awt.Desktop.getDesktop().open(dir)
    }
      .onFailure { notice("$what are in ${dir.path}") }
  }

  private fun viewMenu() =
    JMenu("View").apply {
      add(
        item("Controls", tip = "The app's simulated sensors and services: steps, location, …") {
          controlPanels.toggle()
        },
      )
      add(
        item(
          "Logcat",
          shortcut(KeyEvent.VK_L),
          "The app's log: android.util.Log, as adb logcat shows it",
        ) {
          logcat.toggle()
        },
      )
      if (!glasses) {
        add(
          JCheckBoxMenuItem("Device buttons", railShown).apply {
            accelerator = shortcut(KeyEvent.VK_B)
            toolTipText = "The strip of the device's buttons beside the screen"
            addActionListener {
              railShown = isSelected
              // The device keeps its size: the window grows or shrinks by the strip.
              val size = canvasSizeDp
              resizePanel(size.width, size.height)
            }
          },
        )
        addSeparator()
        add(
          threeDItem.apply {
            accelerator = shortcut(KeyEvent.VK_3, shift = false)
            toolTipText = "The device's body in perspective; drag beside it to turn it"
            addActionListener { toggle3d(isSelected) }
          },
        )
        add(
          item("Face the screen", shortcut(KeyEvent.VK_0, shift = false)) {
            view3d.reset(front = true)
          },
        )
        add(item("Three-quarter view") { view3d.reset() })
      }
      addSeparator()
      add(
        JCheckBoxMenuItem("Frame stats").apply {
          addActionListener {
            showStats = isSelected
            statusText = if (showStats) stats.line() else " "
          }
        },
      )
    }

  private fun helpMenu() =
    JMenu("Help").apply {
      add(
        item("Keyboard and mouse", javax.swing.KeyStroke.getKeyStroke(KeyEvent.VK_F1, 0)) {
          shortcutsHelp()
        },
      )
    }

  /** Help › Keyboard and mouse: what the screen takes, and the menus' shortcuts. */
  private fun shortcutsHelp() {
    val rows = buildList {
      add("Click, drag" to "Touch and swipe")
      add("Press and hold" to "Long press")
      add("Right-click" to "The screen's menu: Back, Home, screenshot")
      add("Wheel" to "Scroll (Shift: sideways)")
      add("Typing" to "Types into the focused field")
      add("Esc" to "Back")
      add("Mouse back button" to "Back")
      add("" to "")
      for (menu in frame.jMenuBar.components.filterIsInstance<JMenu>()) {
        fun walk(m: JMenu) {
          for (c in m.menuComponents) {
            when (c) {
              is JMenu -> walk(c)
              is JMenuItem -> c.accelerator?.let { add(keyText(it) to "${m.text} › ${c.text}") }
            }
          }
        }
        walk(menu)
      }
    }
    val html = buildString {
      append("<html><table cellpadding=3>")
      for ((k, v) in rows) {
        if (k.isEmpty()) append("<tr><td colspan=2><hr></td></tr>")
        else append("<tr><td><b>").append(k).append("</b></td><td>").append(v).append("</td></tr>")
      }
      append("</table></html>")
    }
    JOptionPane.showMessageDialog(frame, html, "Keyboard and mouse", JOptionPane.PLAIN_MESSAGE)
  }

  private fun menus() =
    javax.swing.JMenuBar().apply {
      add(appMenu())
      add(deviceMenu())
      add(captureMenu())
      add(viewMenu())
      add(helpMenu())
    }

  // ---- frames ----------------------------------------------------------------------------------

  private val lock = Any()
  /** Images neither shown nor waiting to be: the reader writes into one of these. */
  private val spare = ArrayDeque<BufferedImage>()
  private var pending: FrameReader.Frame? = null
  private var shown: FrameReader.Frame? = null
  /** Counts the frames read, so the 3D view uploads a frame to its screen once. */
  private var frameVersion = 0L

  /**
   * Turns the 3D view on or off, as the View menu's item does (which it also ticks); [done] says on
   * the event thread whether it is on.
   */
  internal fun show3d(on: Boolean, done: (Boolean) -> Unit = {}) = SwingUtilities.invokeLater {
    threeDItem.isSelected = on
    toggle3d(on, done)
  }

  /** The 3D view's picture on show, at host pixels; null when it is off or not drawn yet. */
  internal fun picture3d(): BufferedImage? = if (threeDBitmap != null) view3d.image() else null

  private fun toggle3d(on: Boolean, done: (Boolean) -> Unit = {}) {
    if (on) {
      view3d.start { started ->
        if (!started) threeDItem.isSelected = false
        threeDOn = started
        done(started)
      }
    } else {
      view3d.stop()
      threeDOn = false
      threeDBitmap = null
      val frame = frameSize
      if (foldable && frame != null) {
        // A foldable's screen may have changed while in 3D: the window takes its size now.
        frameSize = null
        followFrame(frame.width, frame.height)
      } else {
        // In 3D the window and the device were sized apart: the device takes the window's size
        // again.
        val size = canvasSizeDp
        if (resizesDevice && size.width > 0 && size.height > 0) {
          input.resize(size.width, size.height, dpi)
        }
      }
      done(false)
    }
  }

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
        val (w, h) = next.image.width to next.image.height
        recording?.frame(next.image)
        val composeImage = next.image.toComposeImageBitmap()
        synchronized(lock) {
          pending?.let { spare.addLast(it.image) }
          pending = next
          frameVersion++
        }
        view3d.request()
        SwingUtilities.invokeLater {
          followFrame(w, h)
          synchronized(lock) {
            pending?.let { p ->
              shown?.let { spare.addLast(it.image) }
              shown = p
              pending = null
            }
          }
          displayBitmap = composeImage
          stats.painted(next)
          if (showStats && !noticeTimer.isRunning) statusText = stats.line()
        }
      }
    }
  }

  // ---- input helpers ---------------------------------------------------------------------------

  private fun devicePoint(e: MouseEvent): Pair<Int, Int> =
    (e.x * transform).roundToInt() to (e.y * transform).roundToInt()

  /**
   * Where [e] lands on the device: on the flat frame, or cast onto the 3D view's screen (in dp).
   */
  private fun landing(e: MouseEvent): Pair<Int, Int>? =
    if (view3d.on) view3d.devicePoint((e.x / extra).roundToInt(), (e.y / extra).roundToInt())
    else devicePoint(e)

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
    private const val STATUS_HEIGHT_DP = 24

    /**
     * A [widthDp] x [heightDp] device shrunk, its shape kept, so its window ([railDp] beside it,
     * [statusDp] below, a dp being [extra] points) fits [availableWidthPt] x [availableHeightPt];
     * null when it fits already or there is no room to speak of.
     */
    internal fun fitDp(
      widthDp: Int,
      heightDp: Int,
      availableWidthPt: Int,
      availableHeightPt: Int,
      railDp: Int,
      statusDp: Int,
      extra: Double,
    ): Dimension? {
      if (widthDp <= 0 || heightDp <= 0 || extra <= 0) return null
      val roomW = availableWidthPt / extra - railDp
      val roomH = availableHeightPt / extra - statusDp
      if (roomW <= 0 || roomH <= 0) return null
      val factor = minOf(roomW / widthDp, roomH / heightDp)
      if (factor >= 1.0) return null
      return Dimension(
        (widthDp * factor).toInt().coerceAtLeast(1),
        (heightDp * factor).toInt().coerceAtLeast(1),
      )
    }

    /** The strip of device buttons beside the screen. */
    const val RAIL_WIDTH_DP = 44
    private val IS_MAC = System.getProperty("os.name").orEmpty().startsWith("Mac")
    private val FOLDS = listOf("open", "half", "close")
    private val NETWORKS =
      listOf(
        "wifi" to "Wi‑Fi",
        "cellular" to "Mobile data",
        "offline" to "Offline",
      )
    // The strip's icons: SVG path data on a 20-point grid, as the web viewer's.
    private const val ICON_POWER = "M10 3v6M6.2 5.6a6 6 0 1 0 7.6 0"
    private const val ICON_VOL_UP = "M3 8h2.5L9 5v10l-3.5-3H3zM13 10h4M15 8v4"
    private const val ICON_VOL_DOWN = "M3 8h2.5L9 5v10l-3.5-3H3zM13 10h4"
    private const val ICON_BACK = "M13.5 4.5 6.5 10l7 5.5z"
    private const val ICON_HOME = "M4.5 10a5.5 5.5 0 1 0 11 0a5.5 5.5 0 1 0-11 0"
    private const val ICON_RECENTS =
      "M6.5 5h7a1.5 1.5 0 0 1 1.5 1.5v7a1.5 1.5 0 0 1-1.5 1.5h-7A1.5 1.5 0 0 1 5 13.5v-7A1.5 1.5 0 0 1 6.5 5z"
    private const val ICON_ROTATE = "M15.5 8.5A6 6 0 1 0 15 13M15.8 4.5v4h-4"
    private const val ICON_FOLD = "M4 4.5h5v11H4zM11 4.5h5v11h-5z"
    private const val ICON_CAMERA =
      "M3 6h2.8l1.4-2h5.6l1.4 2H17a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1zM7 10.8a3 3 0 1 0 6 0a3 3 0 1 0-6 0"
    private const val ICON_RECORD =
      "M5 10a5 5 0 1 0 10 0a5 5 0 1 0-10 0M8.5 10a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0"
    private const val ICON_STOP = "M6 6h8v8H6z"
    private const val ICON_MORE =
      "M4.1 10a.9.9 0 1 0 1.8 0a.9.9 0 1 0-1.8 0M9.1 10a.9.9 0 1 0 1.8 0a.9.9 0 1 0-1.8 0M14.1 10a.9.9 0 1 0 1.8 0a.9.9 0 1 0-1.8 0"
    /** The Font size menu's choices: Android's own steps, and two larger. */
    val FONT_SCALES =
      listOf(
        0.85 to "Small",
        1.0 to "Default",
        1.15 to "Large",
        1.3 to "Larger",
        1.5 to "Huge",
        2.0 to "Largest",
      )
    const val RESIZE_DEBOUNCE_MS = 150
    private const val SETTLE_PLACEMENT_MS = 300
    private const val NOTICE_MS = 4_000
    private const val BUSY_POLL_MS = 2L
    private const val IDLE_POLL_MS = 8L
    /** Polls without a frame before slowing down: about a quarter of a second. */
    private const val IDLE_POLLS = 125
  }
}
