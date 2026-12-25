package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.ScreenRecording
import ee.schimke.composeai.simulator.video.ScreenImage
import ee.schimke.composeai.simulator.video.ScreenVideo
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `screenshot` in the reply, as the simulator answers it: a PNG, or for a viewer that polls it a
 * JPEG or the next H.264 access unit (`format`), and nothing when the screen is still the one it
 * has (`ifNoneMatch`).
 *
 * A viewer's pixels are the app's live frames, shared with it, so a look at a still screen costs no
 * capture. That stream is open only while viewers ask: with none, the app shares nothing.
 */
internal class AgloseScreen(
  private val ffmpeg: ScreenVideo.Ffmpeg = ScreenVideo.Ffmpeg(::startFfmpeg),
  private val idleMs: Long = IDLE_MS,
) : AutoCloseable {
  private class Picture(val pixels: IntArray, val width: Int, val height: Int) {
    val digest: String = ScreenImage.digest(width, height, pixels)
  }

  /** The frames of [app], and the newest picture they gave. */
  private class Live(val app: AgloseApp) {
    val frames: AgloseFrames = app.frames()
    var picture: Picture? = null

    fun newest(): Picture? {
      val frame = frames.next(if (picture == null) FIRST_FRAME_MS else 0)
      if (frame != null) {
        val pixels = IntArray(frame.width * frame.height)
        frame.copyTo(pixels)
        picture = Picture(pixels, frame.width, frame.height)
      }
      return picture
    }
  }

  private var live: Live? = null
  private var idle: ScheduledFuture<*>? = null

  /**
   * By the app that is asked for, null for the device, and the display: each a video of its own.
   */
  private val videos = HashMap<Pair<String?, Int>, ScreenVideo>()

  /**
   * @param named the package that the request names, if it does
   * @param app whose live frames are [display]'s, or null when it has none
   * @param png takes a picture of [display]
   */
  @Synchronized
  fun answer(
    request: JsonObject,
    named: String?,
    display: Int,
    app: AgloseApp?,
    png: () -> ByteArray,
  ): JsonObject {
    val format = request.string("format") ?: PNG
    require(format in FORMATS) { "screenshot: `format` is one of ${FORMATS.joinToString()}" }
    val known = request.string("ifNoneMatch")
    var taken: ByteArray? = null
    val viewer = FIELDS.any { it in request }
    var picture = app?.takeIf { viewer }?.let(::newest) ?: decode(png().also { taken = it })
    if (format == PNG && picture.digest != known && taken == null) {
      // Lossless is for a screen at rest, which apksim captures as it is now.
      picture = decode(png().also { taken = it })
    }
    return buildJsonObject {
      put("width", picture.width)
      put("height", picture.height)
      put("digest", picture.digest)
      if (picture.digest == known) {
        put("unchanged", true)
        return@buildJsonObject
      }
      val unit =
        if (format != H264) null
        else
          videos
            .getOrPut(named to display) { ScreenVideo(ffmpeg) }
            .encode(
              picture.pixels,
              picture.width,
              picture.height,
              request.boolean("key") ?: false,
            )
      if (unit != null) {
        put("codec", H264)
        put("key", unit.key)
        put("data", Base64.getEncoder().encodeToString(unit.data))
        return@buildJsonObject
      }
      // The host has no encoder: its `codec` says that this is an image.
      val codec = if (format == PNG) PNG else JPEG
      val quality = (request.int("quality") ?: QUALITY).coerceIn(1, 100)
      val bytes =
        if (codec == PNG) taken!!
        else ScreenImage.jpeg(picture.pixels, picture.width, picture.height, quality)
      val data = Base64.getEncoder().encodeToString(bytes)
      put("codec", codec)
      put("data", data)
      put(codec, data)
    }
  }

  /** The newest live frame; null when [app] gives none, as while it ends or starts. */
  private fun newest(app: AgloseApp): Picture? {
    idle?.cancel(false)
    return try {
      val from =
        live?.takeIf { it.app === app }
          ?: run {
            end()
            Live(app).also { live = it }
          }
      idle = TIMER.schedule(::endIfIdle, idleMs, TimeUnit.MILLISECONDS)
      from.newest()
    } catch (_: IOException) {
      end()
      null
    }
  }

  @Synchronized
  private fun endIfIdle() {
    // A request that came as the timer fired has set a timer of its own.
    if ((idle?.getDelay(TimeUnit.MILLISECONDS) ?: 0) <= 0) end()
  }

  private fun end() {
    live?.frames?.close()
    live = null
  }

  @Synchronized
  override fun close() {
    idle?.cancel(false)
    end()
    videos.values.forEach(ScreenVideo::close)
    videos.clear()
  }

  companion object {
    /** The fields of `screenshot` that a viewer uses. */
    val FIELDS: Set<String> = setOf("format", "quality", "ifNoneMatch", "key")

    private const val PNG = "png"
    private const val JPEG = "jpeg"
    private const val H264 = "h264"
    private val FORMATS = setOf(PNG, JPEG, H264)
    private const val QUALITY = 82
    private const val IDLE_MS = 10_000L

    /** A stream starts with the screen as it is; one that does not is an app still starting. */
    private const val FIRST_FRAME_MS = 1_000L

    private val TIMER = Executors.newSingleThreadScheduledExecutor {
      Thread(it, "aglose-screen-timer").apply { isDaemon = true }
    }

    private fun startFfmpeg(arguments: List<String>): Process {
      val exe = ScreenRecording.ffmpeg ?: throw IOException("no ffmpeg with libx264")
      return ProcessBuilder(listOf(exe) + arguments)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    }

    private fun decode(png: ByteArray): Picture {
      val image =
        ImageIO.read(ByteArrayInputStream(png))
          ?: throw IOException("apksim's screenshot is no PNG")
      val (width, height) = image.width to image.height
      return Picture(image.getRGB(0, 0, width, height, null, 0, width), width, height)
    }
  }
}
