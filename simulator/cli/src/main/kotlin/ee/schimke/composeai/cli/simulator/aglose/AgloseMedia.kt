package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.ScreenRecording
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.Timer
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.schedule
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the cameras see (`camera`), and the screen as a movie (`screenrecord`). apksim records
 * Motion-JPEG, which the host's `ffmpeg` makes an MP4 or a GIF of once the recording has stopped.
 *
 * [event] tells of a recording that its time limit or the app's end stopped.
 */
internal class AgloseMedia(
  private val ffmpeg: () -> String? = { ScreenRecording.ffmpeg },
  private val event: (JsonObject) -> Unit,
  private val app: () -> AgloseApp,
) {

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "camera" -> camera(request)
      "screenrecord" -> screenrecord(request)
      else -> error("unreachable: $cmd")
    }

  private fun camera(request: JsonObject): JsonObject {
    if ("image" in request) {
      // Null or empty is the simulator's word for its test card.
      val image = request.string("image")?.ifEmpty { null }?.let { File(it).absoluteFile }
      require(image == null || image.isFile) { "camera: no such image: $image" }
      act(if (image == null) "camera pattern" else "camera image $image")
    }
    val frame = (request["frame"] as? JsonObject)?.string("base64")
    // A live camera's, many a second: nobody reads how the camera is after each.
    if (frame != null) return buildJsonObject { put("answer", act("camera image ${film(frame)}")) }
    if (request.boolean("live") == false) {
      act("camera pattern")
      film.getAndSet(null)?.delete()
    }
    return buildJsonObject { put("answer", act("camera")) }
  }

  /** The live camera's newest frame, which apksim reads before it answers. */
  private val film = AtomicReference<File?>()

  private fun film(base64: String): File {
    val file =
      film.get()
        ?: File.createTempFile("aglose-camera-", ".jpg").also {
          it.deleteOnExit()
          film.set(it)
        }
    file.writeBytes(Base64.getDecoder().decode(base64))
    return file
  }

  private class Recording(
    val file: File,
    val format: String,
    val movie: File,
    val fps: Int,
    val width: Int,
    val height: Int,
  ) {
    val started = System.nanoTime()
    var limit: Timer? = null
    var elapsedMs: Long? = null

    fun describe(state: String, vararg more: Pair<String, String>) = buildJsonObject {
      put("path", file.path)
      put("format", format)
      put("width", width)
      put("height", height)
      put("fps", fps)
      put("elapsedMs", elapsedMs ?: ((System.nanoTime() - started) / 1_000_000))
      put("state", state)
      more.forEach { (key, value) -> put(key, value) }
    }
  }

  private var recording: Recording? = null

  @Synchronized
  private fun screenrecord(request: JsonObject): JsonObject =
    when (val op = request.string("op") ?: if ("path" in request) "start" else "status") {
      "start" -> start(request)
      "stop" -> stop(checkNotNull(recording) { "no recording is running" })
      "status" -> recording?.describe("recording") ?: buildJsonObject { put("state", "idle") }
      else -> throw IllegalArgumentException("screenrecord: `op` is start, stop or status, not $op")
    }

  private fun start(request: JsonObject): JsonObject {
    recording?.let { error("a recording to ${it.file} is running; stop it first") }
    val asked =
      request.string("path")?.let { File(it).absoluteFile }
        ?: File(System.getProperty("java.io.tmpdir"), "screenrecord-${System.currentTimeMillis()}")
    val format =
      when (val named = request.string("format") ?: "auto") {
        "auto" ->
          asked.extension.lowercase().takeIf { it in FORMATS }
            ?: if (ffmpeg() != null) "mp4" else MOVIE
        in FORMATS -> named
        else ->
          throw IllegalArgumentException(
            "screenrecord: `format` is auto, ${FORMATS.joinToString()}, not $named",
          )
      }
    require(format == MOVIE || ffmpeg() != null) {
      "screenrecord: on the aglose backend $format needs ffmpeg with libx264 on the PATH; use a " +
        ".$MOVIE path"
    }
    val fps = request.int("fps") ?: if (format == "gif") GIF_FPS else MOVIE_FPS
    require(fps in 1..MAX_FPS) { "screenrecord: `fps` is 1 to $MAX_FPS, not $fps" }
    val seconds = request.int("maxSeconds") ?: MAX_SECONDS
    require(seconds >= 0) { "screenrecord: `maxSeconds` is 0 or more, not $seconds" }
    val file = File(asked.absoluteFile.parentFile, "${asked.nameWithoutExtension}.$format")
    Files.createDirectories(file.parentFile.toPath())
    // apksim's command has no quotes, so its file is one whose name has no spaces.
    val movie = File.createTempFile("aglose-screen-", ".$MOVIE")
    val screen = app().info()
    try {
      act("record start $movie")
    } catch (e: AgloseCommandFailed) {
      movie.delete()
      throw e
    }
    val made =
      // apksim writes 30 frames a second, and nothing here makes another rate of its own format.
      Recording(
        file,
        format,
        movie,
        if (format == MOVIE) MAX_FPS else fps,
        screen.width,
        screen.height,
      )
    if (seconds > 0) {
      made.limit =
        Timer("aglose-screenrecord", true).apply {
          schedule(seconds * 1000L) { finish("timeLimit", made) }
        }
    }
    recording = made
    return made.describe("recording")
  }

  private fun stop(made: Recording, appEnded: Boolean = false): JsonObject {
    recording = null
    made.limit?.cancel()
    try {
      made.elapsedMs = (System.nanoTime() - made.started) / 1_000_000
      try {
        act("record stop")
      } catch (e: Exception) {
        // A rotation or another size ends the movie, which is whole up to there. An app that has
        // ended cannot answer; what it wrote may still be read.
        if (!appEnded && "not recording" !in e.message.orEmpty()) throw e
      }
      if (made.format == MOVIE) {
        Files.move(
          made.movie.toPath(),
          made.file.toPath(),
          StandardCopyOption.REPLACE_EXISTING,
        )
      } else {
        try {
          convert(made)
        } catch (e: Exception) {
          // What was recorded is not lost with it.
          throw IllegalStateException("${e.message}; the recording is ${kept(made.movie)}", e)
        }
      }
    } finally {
      made.movie.delete()
    }
    return made.describe("stopped")
  }

  /** Ends a recording that nobody stopped, before the app ends or at its time limit. */
  fun finish(reason: String) = finish(reason, null)

  @Synchronized
  private fun finish(reason: String, only: Recording?) {
    val made = recording?.takeIf { only == null || it === only } ?: return
    val told =
      try {
        JsonObject(stop(made, appEnded = reason == EXIT) + ("reason" to JsonPrimitive(reason)))
      } catch (e: Exception) {
        made.describe("failed", "reason" to reason, "error" to (e.message ?: "$e"))
      }
    event(JsonObject(mapOf("event" to JsonPrimitive("screenrecord")) + told))
  }

  private fun kept(movie: File): File {
    val kept = File.createTempFile("screenrecord-", ".$MOVIE")
    Files.move(movie.toPath(), kept.toPath(), StandardCopyOption.REPLACE_EXISTING)
    return kept
  }

  private fun convert(made: Recording) {
    val log = File.createTempFile("aglose-ffmpeg-", ".log")
    try {
      val filter =
        if (made.format == "gif") {
          // As the simulator's GIFs: no side above 720, and one palette for the whole of it.
          "fps=${made.fps},scale='min(720,iw)':'min(720,ih)':force_original_aspect_ratio=decrease," +
            "split[a][b];[a]palettegen[p];[b][p]paletteuse"
        } else {
          // H.264's 4:2:0 needs even sides.
          "fps=${made.fps},scale=trunc(iw/2)*2:trunc(ih/2)*2"
        }
      val codec =
        if (made.format == "gif") emptyList()
        else
          listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p") +
            listOf("-movflags", "+faststart")
      val process =
        ProcessBuilder(
            listOf(ffmpeg()!!, "-hide_banner", "-loglevel", "error", "-nostdin", "-y") +
              listOf("-i", made.movie.path, "-vf", filter) +
              codec +
              made.file.path,
          )
          .redirectErrorStream(true)
          .redirectOutput(log)
          .start()
      val status = process.waitFor()
      check(status == 0) { "ffmpeg exited $status: ${log.readText().trim().take(300)}" }
    } finally {
      log.delete()
    }
  }

  private fun act(line: String): String = app().command(line)

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "camera" to setOf("image", "frame", "live"),
        "screenrecord" to setOf("op", "path", "format", "fps", "maxSeconds"),
      )

    /** The reason of a recording that stopped because the app ended by itself. */
    const val EXIT = "exit"

    /** What apksim itself writes. */
    private const val MOVIE = "avi"
    private val FORMATS = setOf("mp4", "gif", MOVIE)
    private const val MOVIE_FPS = 15
    private const val GIF_FPS = 10
    private const val MAX_FPS = 30
    private const val MAX_SECONDS = 180
  }
}
