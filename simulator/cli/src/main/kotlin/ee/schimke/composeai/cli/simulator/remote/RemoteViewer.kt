package ee.schimke.composeai.cli.simulator.remote

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.cli.simulator.desktop.SimulatorDesktopTheme
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.Executors
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.skia.Image

/**
 * A Compose Multiplatform desktop window onto a remote session: each device's frames as the service
 * streams them, and the mouse, wheel and keyboard sent back as the browser viewer sends them
 * (`touch`, `scroll` or `rotary`, `text`, `key`), with Back, Home and the watch's crown and side
 * button.
 *
 * A device with more than its own display (a phone with AI glasses connected) gets a switch, as the
 * page has: the service's `view` message picks the display the device's frames and input are.
 * Showing the glasses, the wheel and the arrows stroke their touchpad (`touchpad`) and Enter or
 * Space taps it, as on the glasses.
 */
internal class RemoteViewer
private constructor(
  private val frame: ComposeWindow,
  private val states: Map<String, DeviceState>,
  private val launcher: Boolean,
  private val commands: Set<String>,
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

  private class DeviceState(
    val screen: Screen,
    val scale: Double,
    private val send: (JsonObject) -> Unit,
  ) {
    var bitmap by mutableStateOf<ImageBitmap?>(null)
    var deviceW by mutableStateOf(screen.widthPx.coerceAtLeast(1))
    var deviceH by mutableStateOf(screen.heightPx.coerceAtLeast(1))
    var displays by mutableStateOf(screen.displays)
    var activeDisplay by mutableStateOf(screen.display)
    @Volatile var glasses = false

    private var lastStroke = 0L
    private var pendingMove: Pair<Double, Double>? = null
    private var typed = StringBuilder()

    private val moveTimer = Timer(16) { flushMove() }.apply { isRepeats = false }
    private val textTimer = Timer(60) { flushText() }.apply { isRepeats = false }

    val widthDp: Int
      get() = (deviceW * scale).roundToInt().coerceAtLeast(1)

    val heightDp: Int
      get() = (deviceH * scale).roundToInt().coerceAtLeast(1)

    fun show(next: ImageBitmap): Boolean {
      val resized = next.width != deviceW || next.height != deviceH
      if (resized) {
        deviceW = next.width
        deviceH = next.height
      }
      bitmap = next
      return resized
    }

    fun point(x: Double, y: Double, viewW: Int, viewH: Int): Pair<Double, Double> {
      val px = (x / viewW.coerceAtLeast(1) * deviceW).coerceIn(0.0, deviceW.toDouble())
      val py = (y / viewH.coerceAtLeast(1) * deviceH).coerceIn(0.0, deviceH.toDouble())
      return Math.round(px * 10) / 10.0 to Math.round(py * 10) / 10.0
    }

    fun queueMove(pt: Pair<Double, Double>) {
      pendingMove = pt
      if (!moveTimer.isRunning) moveTimer.start()
    }

    fun flushMove() {
      moveTimer.stop()
      val (x, y) = pendingMove ?: return
      pendingMove = null
      fire("touch") {
        put("action", "move")
        put("x", x)
        put("y", y)
      }
    }

    fun queueChar(c: Char) {
      typed.append(c)
      if (!textTimer.isRunning) textTimer.start()
    }

    fun flushText() {
      textTimer.stop()
      if (typed.isEmpty()) return
      val text = typed.toString()
      typed = StringBuilder()
      fire("text") { put("text", text) }
    }

    /** A touchpad stroke, at most one a stroke's length (150 ms) apart. */
    fun stroke(gesture: String) {
      val now = System.nanoTime() / 1_000_000
      if (now - lastStroke < STROKE_MS) return
      lastStroke = now
      fire("touchpad") { put("gesture", gesture) }
    }

    fun fire(cmd: String, args: JsonObjectBuilder.() -> Unit = {}) {
      val message = buildJsonObject {
        put("type", "command")
        put("cmd", cmd)
        put("device", screen.device)
        args()
      }
      // Off the event thread, since the socket's send waits for the network, but in order.
      SENDER.execute { send(message) }
    }

    fun selectDisplay(displayId: Int) {
      if (displayId == activeDisplay) return
      val message = buildJsonObject {
        put("type", "view")
        put("device", screen.device)
        put("display", displayId)
      }
      SENDER.execute { send(message) }
    }
  }

  /** A lane from the service: each device's displays and the one it shows now. */
  fun lane(devices: List<Screen>) = SwingUtilities.invokeLater {
    var changed = false
    for (d in devices) {
      val state = states[d.device] ?: continue
      val shown = d.displays.firstOrNull { it.id == d.display }
      state.glasses = shown?.name == GLASSES_DISPLAY
      state.displays = d.displays
      state.activeDisplay = d.display
      changed = true
    }
    if (changed) resizeToFit()
  }

  /** A frame from the service for [device], PNG or JPEG. */
  fun frame(device: String, bytes: ByteArray) {
    val image =
      runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull() ?: return
    SwingUtilities.invokeLater {
      val resized = states[device]?.show(image) == true
      if (resized) resizeToFit()
    }
  }

  fun close() = SwingUtilities.invokeLater { frame.dispose() }

  private fun resizeToFit() {
    val totalW = states.values.sumOf { it.widthDp } + (states.size + 1) * 16
    val maxH = states.values.maxOfOrNull { it.heightDp } ?: 400
    ee.schimke.composeai.cli.simulator.desktop.sizeComposeWindowContent(
      frame,
      totalW.coerceAtLeast(240),
      maxH + CHROME_DP.toInt(),
    )
  }

  @OptIn(ExperimentalComposeUiApi::class)
  @Composable
  private fun Content() {
    val deviceList = remember { states.values.toList() }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { firstFocus.requestFocus() }

    SimulatorDesktopTheme {
      Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
          horizontalArrangement = Arrangement.spacedBy(16.dp),
          verticalAlignment = Alignment.Top,
        ) {
          deviceList.forEachIndexed { index, state ->
            val focusRequester = if (index == 0) firstFocus else remember { FocusRequester() }
            Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Text(
                  text = state.screen.device.replaceFirstChar(Char::uppercase),
                  style = MaterialTheme.typography.titleSmall,
                )
                if (state.displays.size > 1) {
                  state.displays.forEachIndexed { i, display ->
                    FilterChip(
                      selected = display.id == state.activeDisplay,
                      onClick = {
                        state.selectDisplay(display.id)
                        focusRequester.requestFocus()
                      },
                      label = {
                        Text(
                          label(state.screen.device, display, i),
                          style = MaterialTheme.typography.labelSmall,
                        )
                      },
                      modifier = Modifier.height(26.dp),
                    )
                  }
                }
              }

              Box(
                modifier =
                  Modifier.size(state.widthDp.dp, state.heightDp.dp)
                    .background(Color.Black)
                    .border(1.dp, MaterialTheme.colorScheme.outline)
                    .focusRequester(focusRequester)
                    .focusable()
                    .onPreviewKeyEvent { keyEvent ->
                      val awt =
                        keyEvent.awtEventOrNull as? KeyEvent ?: return@onPreviewKeyEvent false
                      if (awt.isControlDown || awt.isMetaDown || awt.isAltDown) {
                        return@onPreviewKeyEvent false
                      }
                      when (awt.id) {
                        KeyEvent.KEY_PRESSED -> {
                          val key = KEYS[awt.keyCode]
                          val gesture =
                            STROKES[awt.keyCode].takeIf { state.glasses && !awt.isShiftDown }
                          when {
                            gesture != null && "touchpad" in commands -> {
                              state.flushText()
                              state.stroke(gesture)
                              true
                            }
                            awt.keyCode == KeyEvent.VK_ESCAPE -> {
                              state.flushText()
                              state.fire("back")
                              true
                            }
                            key != null -> {
                              state.flushText()
                              state.fire("key") { put("key", key) }
                              true
                            }
                            else -> false
                          }
                        }
                        KeyEvent.KEY_TYPED -> {
                          val c = awt.keyChar
                          if (state.glasses && c == ' ' && "touchpad" in commands) {
                            return@onPreviewKeyEvent true
                          }
                          if (c == KeyEvent.CHAR_UNDEFINED || c.code < 0x20 || c.code == 0x7f) {
                            return@onPreviewKeyEvent false
                          }
                          state.queueChar(c)
                          true
                        }
                        else -> false
                      }
                    }
                    .pointerInput(state) {
                      var down = false
                      awaitPointerEventScope {
                        while (true) {
                          val event = awaitPointerEvent()
                          val awt = event.awtEventOrNull
                          val pos = event.changes.firstOrNull()?.position
                          when (event.type) {
                            PointerEventType.Press -> {
                              val me = awt as? MouseEvent ?: continue
                              if (!SwingUtilities.isLeftMouseButton(me)) continue
                              focusRequester.requestFocus()
                              down = true
                              val p = pos ?: continue
                              val (x, y) =
                                state.point(p.x.toDouble(), p.y.toDouble(), size.width, size.height)
                              state.fire("touch") {
                                put("action", "down")
                                put("x", x)
                                put("y", y)
                              }
                            }
                            PointerEventType.Move -> {
                              if (!down) continue
                              val p = pos ?: continue
                              state.queueMove(
                                state.point(
                                  p.x.toDouble(),
                                  p.y.toDouble(),
                                  size.width,
                                  size.height,
                                ),
                              )
                            }
                            PointerEventType.Release -> {
                              val me = awt as? MouseEvent ?: continue
                              if (!SwingUtilities.isLeftMouseButton(me) || !down) continue
                              down = false
                              state.flushMove()
                              val p = pos ?: continue
                              val (x, y) =
                                state.point(p.x.toDouble(), p.y.toDouble(), size.width, size.height)
                              state.fire("touch") {
                                put("action", "up")
                                put("x", x)
                                put("y", y)
                              }
                            }
                            PointerEventType.Scroll -> {
                              val we = awt as? MouseWheelEvent ?: continue
                              val notches = we.preciseWheelRotation
                              if (notches == 0.0) continue
                              if (state.glasses && "touchpad" in commands) {
                                state.stroke(if (notches > 0) "swipe_forward" else "swipe_backward")
                              } else if (state.screen.device == "watch") {
                                state.fire("rotary") {
                                  put("delta", (-notches).coerceIn(-20.0, 20.0))
                                  put("count", 1)
                                  put("settleMs", 0)
                                }
                              } else if ("scroll" in commands) {
                                val p = pos ?: continue
                                val (x, y) =
                                  state.point(
                                    p.x.toDouble(),
                                    p.y.toDouble(),
                                    size.width,
                                    size.height,
                                  )
                                val amount = (-notches).coerceIn(-50.0, 50.0)
                                state.fire("scroll") {
                                  put("x", x)
                                  put("y", y)
                                  if (we.isShiftDown) {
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
                        }
                      }
                    },
              ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                  val img = state.bitmap ?: return@Canvas
                  drawImage(
                    image = img,
                    dstSize =
                      IntSize(
                        size.width.roundToInt().coerceAtLeast(1),
                        size.height.roundToInt().coerceAtLeast(1),
                      ),
                    filterQuality = FilterQuality.Medium,
                  )
                }
              }

              Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ControlButton("◁") { state.fire("back") }
                if (launcher) ControlButton("○") { state.fire("home") }
                if (state.screen.device == "phone" && "rotate" in commands) {
                  ControlButton("⟳") { state.fire("rotate") }
                }
                if (state.screen.device == "watch") {
                  ControlButton("▲") {
                    state.fire("rotary") {
                      put("delta", 1)
                      put("count", 3)
                    }
                  }
                  ControlButton("▼") {
                    state.fire("rotary") {
                      put("delta", -1)
                      put("count", 3)
                    }
                  }
                  ControlButton("●") { state.fire("key") { put("key", "STEM_PRIMARY") } }
                }
              }
            }
          }
        }
      }
    }
  }

  @Composable
  private fun ControlButton(label: String, onClick: () -> Unit) {
    FilledTonalButton(
      onClick = onClick,
      shape = RoundedCornerShape(6.dp),
      contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
      modifier = Modifier.height(28.dp),
    ) {
      Text(label, style = MaterialTheme.typography.labelMedium)
    }
  }

  companion object {
    /** The viewer's own controls below the streams, in dp. */
    private const val CHROME_DP = 96.0
    /** The window's title bar, frame and menu bar, in points: a margin for any window manager. */
    private const val WINDOW_FRAME_PT = 80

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
      /** Session › Continue in browser: this session, opened on the web viewer too. */
      openInBrowser: (() -> Unit)? = null,
    ): RemoteViewer? {
      if (GraphicsEnvironment.isHeadless()) {
        System.err.println("[remote] no display for --window; running without one")
        return null
      }
      var viewer: RemoteViewer? = null
      SwingUtilities.invokeAndWait {
        ee.schimke.composeai.cli.simulator.desktop.HostUiScale.scaleSwingFonts()
        // The room for a stream, in dp (a dp is the host's fractional scale's worth of points): the
        // screen less its panels, the window's frame and menu, and the viewer's own controls
        // ([CHROME_DP], which resizeToFit adds below the streams).
        val extra = ee.schimke.composeai.cli.simulator.desktop.HostUiScale.extra
        val usableH =
          ee.schimke.composeai.cli.simulator.desktop.usableScreen(null)?.height
            ?: Toolkit.getDefaultToolkit().screenSize.height
        val screenH = ((usableH - WINDOW_FRAME_PT) / extra - CHROME_DP).coerceAtLeast(160.0)
        val frame = ComposeWindow()
        frame.title = title
        frame.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        val states = LinkedHashMap<String, DeviceState>()
        for (d in devices) {
          val maxH = screenH.coerceAtMost(if (d.device == "watch") 454.0 else 960.0)
          val scale = (maxH / d.heightPx.coerceAtLeast(1)).coerceAtMost(1.0)
          states[d.device] = DeviceState(d, scale, send)
        }
        val created = RemoteViewer(frame, states, launcher, commands, send)
        if (openInBrowser != null) {
          frame.jMenuBar =
            javax.swing.JMenuBar().apply {
              add(
                javax.swing.JMenu("Session").apply {
                  add(
                    javax.swing.JMenuItem("Continue in browser").apply {
                      toolTipText =
                        "Opens this session on the web viewer; this window stays on it too"
                      addActionListener { openInBrowser() }
                    },
                  )
                },
              )
            }
        }
        frame.setContent { created.Content() }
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
        created.lane(devices)
        created.resizeToFit()
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
        viewer = created
      }
      return viewer
    }
  }
}
