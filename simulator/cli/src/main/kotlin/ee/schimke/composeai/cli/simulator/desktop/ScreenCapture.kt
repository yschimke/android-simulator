package ee.schimke.composeai.cli.simulator.desktop

import java.awt.Color
import java.awt.Image
import java.awt.RenderingHints
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.metadata.IIOMetadataNode
import javax.imageio.stream.ImageOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Screenshots and screen recordings of the desktop window, made from the frames the shell already
 * has: a screenshot is the frame on the screen at the device's own pixels, and a recording is the
 * frames as they arrive, so neither asks anything of the simulator.
 *
 * They are saved in the host's pictures and videos folders ([picturesDir], [videosDir]), in an
 * `Android Simulator` folder of each, named for the app and the time.
 */
internal object ScreenCapture {
  private const val FOLDER = "Android Simulator"

  /** `~/Pictures/Android Simulator`, or the home folder's own when there is no `Pictures`. */
  fun picturesDir(home: File = File(System.getProperty("user.home"))): File =
    File(firstDir(home, "Pictures") ?: home, FOLDER)

  /** `~/Videos/Android Simulator` (`~/Movies` on macOS), else beside the screenshots. */
  fun videosDir(home: File = File(System.getProperty("user.home"))): File =
    File(firstDir(home, "Videos", "Movies") ?: firstDir(home, "Pictures") ?: home, FOLDER)

  private fun firstDir(home: File, vararg names: String): File? =
    names.map { File(home, it) }.firstOrNull { it.isDirectory }

  /** `<title>-20261202-101112.<extension>`, with what a file name cannot hold replaced. */
  fun fileName(
    title: String,
    extension: String,
    now: LocalDateTime = LocalDateTime.now(),
  ): String {
    val stem =
      title.trim().replace(Regex("[^\\p{L}\\p{N}._ -]+"), "_").trim('.', ' ').take(60).ifEmpty {
        "screen"
      }
    return "$stem-${now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.$extension"
  }

  /** A name in [dir] no file has yet: [name], or with `-2`, `-3`… before the extension. */
  fun unique(dir: File, name: String): File {
    var file = File(dir, name)
    var n = 2
    while (file.exists()) {
      file = File(dir, name.substringBeforeLast('.') + "-$n." + name.substringAfterLast('.'))
      n++
    }
    return file
  }

  /** Writes [image] as a PNG into [dir], made if need be, and returns the file. */
  fun savePng(image: BufferedImage, dir: File, title: String): File {
    dir.mkdirs()
    val file = unique(dir, fileName(title, "png"))
    val partial = File(dir, ".${file.name}.part")
    check(ImageIO.write(image, "png", partial)) { "no PNG writer" }
    check(partial.renameTo(file)) { "could not write $file" }
    return file
  }

  /** A copy of [image] that the frame reader's recycling cannot change. */
  fun copy(image: BufferedImage): BufferedImage =
    BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also {
      val g = it.createGraphics()
      g.drawImage(image, 0, 0, null)
      g.dispose()
    }

  /** [image] for the host's clipboard. */
  class ImageSelection(private val image: Image) : Transferable {
    override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor

    override fun getTransferData(flavor: DataFlavor): Any {
      if (flavor != DataFlavor.imageFlavor) throw UnsupportedFlavorException(flavor)
      return image
    }
  }
}

/**
 * A recording of the window's frames into [file]: an MP4 through `ffmpeg` when the host has one
 * with an H.264 encoder ([Format.MP4]), else an animated GIF, which the JDK writes itself
 * ([Format.GIF]).
 *
 * The device draws only when something changes, so a recording keeps its own clock: a ticker takes
 * the latest frame [Format.fps] times a second, and a frame that is still on the screen is written
 * again (MP4) or held for longer (GIF). The size is the first frame's, at most [Format.maxSide]
 * across; a later frame of another size (the window resized, the device rotated) is fitted into it,
 * letterboxed, rather than starting a second video.
 */
internal class ScreenRecording
private constructor(
  val file: File,
  val format: Format,
  first: BufferedImage,
  private val ffmpeg: String?,
) {
  enum class Format(val extension: String, val fps: Int, val maxSide: Int) {
    MP4("mp4", 30, 1920),
    GIF("gif", 10, 720),
  }

  private val canvas: BufferedImage
  private val lock = Any()
  private var version = 0L
  @Volatile private var stopped = false
  private val ticker: Thread
  private var failure: Throwable? = null

  private var process: Process? = null
  private var pipe: OutputStream? = null
  private var gif: GifWriter? = null

  init {
    val fit = min(1.0, format.maxSide.toDouble() / max(first.width, first.height))
    // Even sizes: H.264 with 4:2:0 chroma needs them.
    val w = max(2, (first.width * fit).roundToInt() and 1.inv())
    val h = max(2, (first.height * fit).roundToInt() and 1.inv())
    canvas = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    frame(first)
    file.parentFile?.mkdirs()
    when (format) {
      Format.MP4 -> {
        val p =
          ProcessBuilder(
              ffmpeg!!,
              "-hide_banner",
              "-loglevel",
              "error",
              "-y",
              "-f",
              "rawvideo",
              "-pix_fmt",
              "bgra",
              "-s",
              "${w}x$h",
              "-r",
              "${format.fps}",
              "-i",
              "-",
              "-c:v",
              "libx264",
              "-preset",
              "veryfast",
              "-crf",
              "20",
              "-pix_fmt",
              "yuv420p",
              "-movflags",
              "+faststart",
              file.path,
            )
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        process = p
        pipe = p.outputStream.buffered(w * h * 4)
      }
      Format.GIF -> gif = GifWriter(ImageIO.createImageOutputStream(file))
    }
    ticker =
      Thread(::tick, "desktop-recording").apply {
        isDaemon = true
        start()
      }
  }

  /** A frame as the window got it; copied, so the caller may reuse [image] once this returns. */
  fun frame(image: BufferedImage) {
    if (stopped) return
    synchronized(lock) {
      val g = canvas.createGraphics()
      g.color = Color.BLACK
      g.fillRect(0, 0, canvas.width, canvas.height)
      val fit = min(canvas.width.toDouble() / image.width, canvas.height.toDouble() / image.height)
      val w = (image.width * fit).roundToInt()
      val h = (image.height * fit).roundToInt()
      if (fit != 1.0) {
        g.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION,
          RenderingHints.VALUE_INTERPOLATION_BILINEAR,
        )
      }
      g.drawImage(image, (canvas.width - w) / 2, (canvas.height - h) / 2, w, h, null)
      g.dispose()
      version++
    }
  }

  /** How long this has been recording. */
  val elapsedMs: Long
    get() = (System.nanoTime() - startedNanos) / 1_000_000

  private val startedNanos = System.nanoTime()

  private fun tick() {
    val periodNanos = 1_000_000_000L / format.fps
    var next = System.nanoTime()
    var written = -1L
    var held: BufferedImage? = null
    var heldTicks = 0
    val bytes = ByteBuffer.allocate(canvas.width * canvas.height * 4).order(ByteOrder.LITTLE_ENDIAN)
    try {
      while (!stopped) {
        when (format) {
          Format.MP4 -> {
            synchronized(lock) {
              if (version != written) {
                bytes.clear()
                bytes.asIntBuffer().put((canvas.raster.dataBuffer as DataBufferInt).data)
                written = version
              }
            }
            pipe!!.write(bytes.array())
          }
          Format.GIF -> {
            val changed =
              synchronized(lock) {
                if (version == written) null
                else {
                  written = version
                  ScreenCapture.copy(canvas)
                }
              }
            if (changed != null) {
              held?.let { gif!!.write(it, heldTicks * 100 / format.fps) }
              held = changed
              heldTicks = 0
            }
            heldTicks++
          }
        }
        next += periodNanos
        val wait = next - System.nanoTime()
        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait) else next = System.nanoTime()
      }
      held?.let { gif?.write(it, max(1, heldTicks) * 100 / format.fps) }
    } catch (e: InterruptedException) {
      held?.let { gif?.write(it, max(1, heldTicks) * 100 / format.fps) }
    } catch (e: Throwable) {
      failure = e
    }
  }

  /** Stops, finishes the file and returns it; throws when it could not be written. */
  fun stop(): File {
    stopped = true
    ticker.join(5_000)
    gif?.close()
    pipe?.let { runCatching { it.close() } }
    process?.let { p ->
      if (!p.waitFor(60, TimeUnit.SECONDS)) p.destroyForcibly()
      if (failure == null && p.exitValue() != 0)
        failure = IllegalStateException("ffmpeg exited ${p.exitValue()}")
    }
    failure?.let { throw it }
    return file
  }

  private class GifWriter(private val out: ImageOutputStream) {
    private val writer = ImageIO.getImageWritersByFormatName("gif").next()
    private var started = false

    init {
      writer.output = out
    }

    fun write(image: BufferedImage, delayCs: Int) {
      if (!started) {
        writer.prepareWriteSequence(null)
        started = true
      }
      val type = ImageTypeSpecifier.createFromRenderedImage(image)
      val meta = writer.getDefaultImageMetadata(type, null)
      val format = meta.nativeMetadataFormatName
      val root = meta.getAsTree(format) as IIOMetadataNode
      child(root, "GraphicControlExtension").apply {
        setAttribute("disposalMethod", "none")
        setAttribute("userInputFlag", "FALSE")
        setAttribute("transparentColorFlag", "FALSE")
        setAttribute("delayTime", "${delayCs.coerceIn(2, 65_535)}")
        setAttribute("transparentColorIndex", "0")
      }
      val apps = child(root, "ApplicationExtensions")
      if (apps.length == 0) {
        apps.appendChild(
          IIOMetadataNode("ApplicationExtension").apply {
            setAttribute("applicationID", "NETSCAPE")
            setAttribute("authenticationCode", "2.0")
            // Loop for ever.
            userObject = byteArrayOf(1, 0, 0)
          },
        )
      }
      meta.setFromTree(format, root)
      writer.writeToSequence(IIOImage(image, null, meta), null)
    }

    private fun child(root: IIOMetadataNode, name: String): IIOMetadataNode {
      for (i in 0 until root.length) {
        val node = root.item(i)
        if (node.nodeName.equals(name, ignoreCase = true)) return node as IIOMetadataNode
      }
      return IIOMetadataNode(name).also(root::appendChild)
    }

    fun close() {
      if (started) writer.endWriteSequence()
      writer.dispose()
      out.close()
    }
  }

  companion object {
    /** `ffmpeg` on the `PATH` with `libx264`, looked for once. */
    private val ffmpeg: String? by lazy {
      val exe = if (System.getProperty("os.name").startsWith("Windows")) "ffmpeg.exe" else "ffmpeg"
      val found =
        System.getenv("PATH")
          .orEmpty()
          .split(File.pathSeparator)
          .map { File(it, exe) }
          .firstOrNull { it.isFile && it.canExecute() } ?: return@lazy null
      runCatching {
        val p =
          ProcessBuilder(found.path, "-hide_banner", "-encoders").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS)
        found.path.takeIf { "libx264" in out }
      }
        .getOrNull()
    }

    /** The format a recording started now would have. */
    fun format(): Format = if (ffmpeg != null) Format.MP4 else Format.GIF

    /** Starts recording into [dir] from [first], the frame on the screen now. */
    fun start(
      dir: File,
      title: String,
      first: BufferedImage,
      format: Format = format(),
    ): ScreenRecording =
      ScreenRecording(
        ScreenCapture.unique(
          dir.also(File::mkdirs),
          ScreenCapture.fileName(title, format.extension),
        ),
        format,
        first,
        if (format == Format.MP4) ffmpeg else null,
      )
  }
}
