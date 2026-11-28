package ee.schimke.composeai.cli.simulator.desktop

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Dimension
import java.awt.Point
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

/**
 * The desk clock with no window: the face written to [target], a PNG, every [everyS] seconds, for
 * what shows a still and refreshes it (a macOS or KDE widget, an xscreensaver hack, a tray icon of
 * another program, a status bar). Needs no display.
 *
 * [mode] says what the face looks like between and in the stills ([Mode]). The PNG is written
 * beside [target] and moved over it, so a reader never sees half a file; at [sizePx] across, cut to
 * a disc on transparency (or square, with the watch's black corners, with [round] false), or
 * centred on a black [canvas] (a screensaver's window). [afterWrite] runs after each still: the
 * xscreensaver hack puts it on its window.
 */
internal class StillWriter(
  private val frames: File,
  private val target: File,
  private val everyS: Int,
  private val mode: Mode,
  private val sizePx: Int?,
  private val round: Boolean,
  private val input: DesktopInput,
  private val log: (String) -> Unit,
  private val canvas: Dimension? = null,
  private val afterWrite: ((File) -> Unit)? = null,
) : ShellWindow {

  enum class Mode {
    /**
     * Ambient between stills; each still wakes the watch, takes its first new frame and puts it
     * back to sleep: the face as you see it when you look, for about an ambient face's cost.
     */
    PEEK,
    /** Ambient throughout: the stills are the ambient outline. The cheapest. */
    AMBIENT,
    /**
     * Awake throughout: for stills a second apart (a screensaver), where waking each would cost
     * more.
     */
    AWAKE,
  }

  private val closed = AtomicBoolean(false)
  @Volatile private var screen = "on"
  @Volatile private var written = 0L
  @Volatile private var lastWriteMs = 0L
  private val stats = DesktopWindow.FrameStats()

  override val owner: java.awt.Frame? = null
  override val scale = 1.0
  override val dpi = DesktopWindow.DEFAULT_DPI
  override val resizesDevice = false

  override fun show() {
    Thread(::run, "desk-clock-stills").apply { isDaemon = true }.start()
  }

  override fun close() {
    closed.set(true)
  }

  override fun setTitle(title: String) = Unit

  override fun notice(message: String) = log(message)

  override fun panelSizeDp() = Dimension(sizePx ?: 0, sizePx ?: 0)

  override fun panelOnScreen(): Point? = null

  override fun resizePanel(widthDp: Int, heightDp: Int) = Unit

  override fun stats() = stats.snapshot()

  override fun screenState(state: String) {
    screen = state
  }

  override fun describe(): Map<String, Any> =
    mapOf(
      "still" to target.path,
      "everyS" to everyS,
      "mode" to mode.name.lowercase(),
      "stillsWritten" to written,
      "lastStillMs" to lastWriteMs,
      "screen" to screen,
    )

  private fun run() {
    FrameReader(frames).use { reader ->
      // The first frame, whatever the screen: the face exists.
      var frame = waitForFrame(reader, FIRST_FRAME_MS) ?: return
      write(frame)
      if (mode != Mode.AWAKE) input.ambient(true)
      while (!closed.get()) {
        sleepUntilNextStill()
        if (closed.get()) return
        if (mode == Mode.PEEK) {
          input.ambient(false)
          // The newest frame once the wake has settled: the first frames after it are still the
          // outline, until the face's own interactive frame (drawn off the main thread) lands.
          waitFor(WAKE_MS) { screen == "on" }
          Thread.sleep(PEEK_SETTLE_MS)
          frame = reader.read() ?: waitForFrame(reader, WAKE_MS) ?: frame
          input.ambient(true)
        } else {
          frame = reader.read() ?: frame
        }
        write(frame)
      }
    }
  }

  /**
   * Until the next multiple of [everyS] on the wall clock: a minute's still lands on the minute.
   */
  private fun sleepUntilNextStill() {
    val period = everyS * 1000L
    val now = System.currentTimeMillis()
    // Just after the boundary, so a face that changes on the minute has changed.
    val next = (now / period + 1) * period + SETTLE_MS
    Thread.sleep((next - now).coerceAtLeast(1))
  }

  private fun waitFor(ms: Long, condition: () -> Boolean) {
    val until = System.nanoTime() + ms * 1_000_000
    while (!condition() && System.nanoTime() < until && !closed.get()) Thread.sleep(20)
  }

  private fun waitForFrame(reader: FrameReader, ms: Long): FrameReader.Frame? {
    val until = System.nanoTime() + ms * 1_000_000
    while (!closed.get() && System.nanoTime() < until) {
      reader.read()?.let {
        return it
      }
      Thread.sleep(20)
    }
    return null
  }

  private fun write(frame: FrameReader.Frame) {
    val started = System.nanoTime()
    val face = still(frame.image, sizePx ?: frame.image.width, round)
    val image = canvas?.let { centred(face, it) } ?: face
    target.absoluteFile.parentFile?.mkdirs()
    val tmp = File(target.absoluteFile.parentFile, ".${target.name}.tmp")
    ImageIO.write(image, "png", tmp)
    Files.move(
      tmp.toPath(),
      target.toPath(),
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE,
    )
    stats.painted(frame)
    written++
    lastWriteMs = (System.nanoTime() - started) / 1_000_000
    afterWrite?.let { runCatching { it(target) }.onFailure { e -> log("${e.message}") } }
  }

  companion object {
    private const val FIRST_FRAME_MS = 120_000L
    private const val WAKE_MS = 3_000L
    private const val SETTLE_MS = 300L
    private const val PEEK_SETTLE_MS = 1_200L

    /** [face] in the middle of a black [canvas]. */
    fun centred(face: BufferedImage, canvas: Dimension): BufferedImage {
      val out = BufferedImage(canvas.width, canvas.height, BufferedImage.TYPE_INT_RGB)
      val g = out.createGraphics()
      g.color = Color.BLACK
      g.fillRect(0, 0, canvas.width, canvas.height)
      g.drawImage(face, (canvas.width - face.width) / 2, (canvas.height - face.height) / 2, null)
      g.dispose()
      return out
    }

    /** [image] at [size] pixels across: a disc on transparency when [round], else as it is. */
    fun still(image: BufferedImage, size: Int, round: Boolean): BufferedImage {
      val out = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
      val g = out.createGraphics()
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g.setRenderingHint(
        RenderingHints.KEY_INTERPOLATION,
        RenderingHints.VALUE_INTERPOLATION_BICUBIC,
      )
      if (round) {
        g.color = Color.WHITE
        g.fill(Ellipse2D.Double(0.0, 0.0, size.toDouble(), size.toDouble()))
        g.composite = AlphaComposite.SrcIn
      }
      g.drawImage(image, 0, 0, size, size, null)
      g.dispose()
      return out
    }
  }
}
