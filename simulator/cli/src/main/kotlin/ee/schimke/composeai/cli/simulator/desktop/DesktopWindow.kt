package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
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
 * Mouse and keys go to [input] in device pixels: the left button touches, the right one long
 * presses (Android's context menu), the wheel scrolls under the pointer, typed characters are typed
 * (`keyTyped`, so the host's layout and input method decide what they are), and the keys
 * [KeyMapping] maps are pressed. A status line along the bottom shows what the shell did for the
 * app (a link opened, a file saved) and, from the View menu, the frame rate.
 *
 * The Device menu takes a screenshot (saved, or copied to the clipboard), records the screen
 * ([ScreenRecording]) and changes the device's dark theme and font size; a rotation swaps the
 * window's width and height, which resizes the device as dragging would.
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
  @Volatile private var canvasSizeDp = Dimension(initialWidthDp, initialHeightDp)

  /** Host pixels per window point: the screen's scale factor. */
  override val scale: Double
    get() = frame.graphicsConfiguration?.defaultTransform?.scaleX?.takeIf { it > 0 } ?: 1.0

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
  private val recordItem = javax.swing.JMenuItem("Start recording")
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
        Dimension(initialWidthDp, initialHeightDp + STATUS_HEIGHT_DP)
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
      sizeComposeWindowContent(frame, canvasSizeDp.width, canvasSizeDp.height + STATUS_HEIGHT_DP)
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
    sizeComposeWindowContent(frame, widthDp, heightDp + STATUS_HEIGHT_DP)
    // Grown past the screen's edge: back onto it, title bar first.
    val screen = frame.graphicsConfiguration.bounds
    val x = frame.x.coerceAtMost(screen.x + screen.width - frame.width).coerceAtLeast(screen.x)
    val y = frame.y.coerceAtMost(screen.y + screen.height - frame.height).coerceAtLeast(screen.y)
    frame.setLocation(x, y)
  }

  override fun stats() = stats.snapshot()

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
      Box(
        modifier =
          Modifier.weight(1f)
            .fillMaxWidth()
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
                        MouseEvent.BUTTON3 -> point?.let { input.longPress(it.first, it.second) }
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
      recordItem.text = "Start recording"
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

  private fun deviceMenu() =
    javax.swing.JMenu("Device").apply {
      add(
        javax.swing.JMenuItem("Save screenshot").apply {
          accelerator = shortcut(KeyEvent.VK_S)
          addActionListener { screenshot() }
        },
      )
      add(
        javax.swing.JMenuItem("Copy screenshot").apply {
          accelerator = shortcut(KeyEvent.VK_C)
          addActionListener { copyScreenshot() }
        },
      )
      add(
        recordItem.apply {
          accelerator = shortcut(KeyEvent.VK_R)
          addActionListener { Thread({ toggleRecording() }, "desktop-record").start() }
        },
      )
      addSeparator()
      // The glasses' display has one orientation.
      if (!glasses) {
        add(
          javax.swing.JMenuItem("Rotate").apply {
            accelerator = shortcut(KeyEvent.VK_O)
            addActionListener { rotate() }
          },
        )
      }
      if (!glasses) {
        add(
          foldMenu.apply {
            toolTipText = "A foldable's hinge, turned as a hand turns it"
            add(
              javax.swing.JMenuItem("Open flat").apply {
                accelerator = shortcut(KeyEvent.VK_U)
                addActionListener { input.fold("open") }
              },
            )
            add(
              javax.swing.JMenuItem("Half open").apply {
                accelerator = shortcut(KeyEvent.VK_H)
                addActionListener { input.fold("half") }
              },
            )
            add(
              javax.swing.JMenuItem("Close").apply {
                accelerator = shortcut(KeyEvent.VK_F)
                addActionListener { input.fold("close") }
              },
            )
          },
        )
      }
      add(nightItem.apply { addActionListener { input.nightMode(isSelected) } })
      add(
        javax.swing.JMenu("Font size").apply {
          for ((scale, label) in FONT_SCALES) {
            val item =
              javax.swing.JRadioButtonMenuItem(label).apply {
                isSelected = scale == 1.0
                addActionListener { input.fontScale(scale) }
              }
            fontGroup.add(item)
            fontItems[scale] = item
            add(item)
          }
        },
      )
      addSeparator()
      add(
        javax.swing.JMenuItem("Open screenshots folder").apply {
          addActionListener {
            runCatching {
              picturesDir.mkdirs()
              java.awt.Desktop.getDesktop().open(picturesDir)
            }
              .onFailure { notice("Screenshots are in ${picturesDir.path}") }
          }
        },
      )
    }

  private fun menus() =
    javax.swing.JMenuBar().apply {
      add(deviceMenu())
      add(
        javax.swing.JMenu("View").apply {
          add(
            javax.swing.JMenuItem("Controls").apply {
              toolTipText = "The app's simulated sensors and services: steps, location, …"
              addActionListener { controlPanels.toggle() }
            },
          )
          add(
            javax.swing.JMenuItem("Logcat").apply {
              toolTipText = "The app's log: android.util.Log, as adb logcat shows it"
              accelerator = shortcut(KeyEvent.VK_L)
              addActionListener { logcat.toggle() }
            },
          )
          if (!glasses) {
            addSeparator()
            add(
              threeDItem.apply {
                accelerator = shortcut(KeyEvent.VK_3, shift = false)
                toolTipText = "The device's body in perspective; drag beside it to turn it"
                addActionListener { toggle3d(isSelected) }
              },
            )
            add(
              javax.swing.JMenuItem("Face the screen").apply {
                accelerator = shortcut(KeyEvent.VK_0, shift = false)
                addActionListener { view3d.reset(front = true) }
              },
            )
            add(
              javax.swing.JMenuItem("Three-quarter view").apply {
                addActionListener { view3d.reset() }
              },
            )
            addSeparator()
          }
          add(
            javax.swing.JCheckBoxMenuItem("Frame stats").apply {
              addActionListener {
                showStats = isSelected
                statusText = if (showStats) stats.line() else " "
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
    (e.x * scale).roundToInt() to (e.y * scale).roundToInt()

  /** Where [e] lands on the device: on the flat frame, or cast onto the 3D view's screen. */
  private fun landing(e: MouseEvent): Pair<Int, Int>? =
    if (view3d.on) view3d.devicePoint(e.x, e.y) else devicePoint(e)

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
