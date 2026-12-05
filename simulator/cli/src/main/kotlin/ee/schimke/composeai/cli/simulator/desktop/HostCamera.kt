package ee.schimke.composeai.cli.simulator.desktop

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream

/** This computer's own camera, filming for the app once the person has said it may. */
internal fun interface HostCamera {
  /**
   * Starts filming with the camera facing [facing] (`front` or `back`, a preference: a computer has
   * the one it has): each frame, a JPEG, to [onFrame] on a thread of the camera's own, then [onEnd]
   * with why it stopped, or null when it was closed. Throws when there is no camera to film with.
   */
  fun open(facing: String, onFrame: (ByteArray) -> Unit, onEnd: (String?) -> Unit): AutoCloseable
}

/**
 * The camera through `ffmpeg` on the `PATH`: `v4l2` on Linux, `avfoundation` on macOS (which asks
 * the person for the terminal's or app's camera permission itself) and DirectShow on Windows, at up
 * to 640 wide and 15 frames a second, as a stream of JPEGs.
 */
internal object FfmpegCamera : HostCamera {

  private val os = System.getProperty("os.name").orEmpty()

  override fun open(
    facing: String,
    onFrame: (ByteArray) -> Unit,
    onEnd: (String?) -> Unit,
  ): AutoCloseable {
    val ffmpeg = ffmpeg() ?: throw IOException("filming needs ffmpeg on the PATH")
    val input = input(ffmpeg) ?: throw IOException("no camera found")
    val command =
      listOf(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin") +
        input +
        listOf(
          "-an",
          "-vf",
          "fps=15,scale='min(640,iw)':-2",
          "-q:v",
          "5",
          "-f",
          "mpjpeg",
          "pipe:1",
        )
    val process = ProcessBuilder(command).start()
    val errors = StringBuilder()
    Thread(
        {
          runCatching {
            process.errorStream.bufferedReader().forEachLine {
              synchronized(errors) { if (errors.length < 2_000) errors.appendLine(it) }
            }
          }
        },
        "host-camera-stderr",
      )
      .apply { isDaemon = true }
      .start()
    val closed = java.util.concurrent.atomic.AtomicBoolean()
    Thread(
        {
          runCatching {
            DataInputStream(process.inputStream.buffered()).use { input ->
              while (true) onFrame(nextPart(input) ?: break)
            }
          }
          process.waitFor()
          onEnd(
            if (closed.get()) null
            else synchronized(errors) { errors.toString().trim() }.ifEmpty { "the camera stopped" },
          )
        },
        "host-camera",
      )
      .apply { isDaemon = true }
      .start()
    return AutoCloseable {
      closed.set(true)
      process.destroy()
    }
  }

  /** `ffmpeg`'s arguments for the default camera on this OS, or null when it has none. */
  private fun input(ffmpeg: String): List<String>? =
    when {
      os.startsWith("Mac") -> listOf("-f", "avfoundation", "-framerate", "30", "-i", "0")
      os.startsWith("Windows") ->
        dshowCamera(ffmpeg)?.let { listOf("-f", "dshow", "-i", "video=$it") }
      else ->
        (0..9)
          .map { File("/dev/video$it") }
          .firstOrNull { it.exists() }
          ?.let { listOf("-f", "v4l2", "-i", it.path) }
    }

  private fun dshowCamera(ffmpeg: String): String? = dshowDevice(ffmpeg, "video")

  /** The first DirectShow device of [kind] (`video` or `audio`) `ffmpeg` lists. */
  fun dshowDevice(ffmpeg: String, kind: String): String? {
    val listing =
      runCatching {
        val p =
          ProcessBuilder(ffmpeg, "-hide_banner", "-list_devices", "true", "-f", "dshow", "-i", "x")
            .redirectErrorStream(true)
            .start()
        p.inputStream.bufferedReader().readText().also { p.waitFor() }
      }
        .getOrNull() ?: return null
    return Regex("\"([^\"]+)\"\\s*\\($kind\\)").find(listing)?.groupValues?.get(1)
  }

  fun ffmpeg(): String? {
    val exe = if (os.startsWith("Windows")) "ffmpeg.exe" else "ffmpeg"
    return System.getenv("PATH")
      .orEmpty()
      .split(File.pathSeparator)
      .map { File(it, exe) }
      .firstOrNull { it.canExecute() }
      ?.path
  }

  /**
   * The next part of an `ffmpeg -f mpjpeg` stream (a boundary, headers with its `Content-length`, a
   * blank line, then that many bytes), or null at its end.
   */
  fun nextPart(input: DataInputStream): ByteArray? {
    var length = -1
    var headers = false
    while (true) {
      val line = line(input) ?: return null
      if (line.isEmpty()) {
        if (headers) break else continue
      }
      if (line.startsWith("--")) {
        headers = true
        continue
      }
      val name = line.substringBefore(':', "")
      if (name.trim().equals("Content-length", ignoreCase = true)) {
        length = line.substringAfter(':').trim().toInt()
      }
    }
    if (length < 0) throw IOException("an mpjpeg part without a Content-length")
    return ByteArray(length).also {
      try {
        input.readFully(it)
      } catch (_: EOFException) {
        return null
      }
    }
  }

  private fun line(input: InputStream): String? {
    val line = StringBuilder()
    while (true) {
      val b = input.read()
      if (b == -1) return line.takeIf { it.isNotEmpty() }?.toString()
      if (b == '\n'.code) return line.toString().removeSuffix("\r")
      if (line.length > 1024) throw IOException("not an mpjpeg stream")
      line.append(b.toChar())
    }
  }
}

/** This computer's own microphone, recording for the app once the person has said it may. */
internal fun interface HostMicrophone {
  /**
   * Starts recording: its sound, 16-bit little-endian mono at [FfmpegMicrophone.RATE], to
   * [onSamples] in chunks on a thread of its own, then [onEnd] with why it stopped, or null when it
   * was closed. Throws when there is no microphone to record with.
   */
  fun open(onSamples: (ByteArray) -> Unit, onEnd: (String?) -> Unit): AutoCloseable
}

/**
 * The microphone through `ffmpeg` on the `PATH`: PulseAudio (or PipeWire's) default source on
 * Linux, `avfoundation` on macOS (which asks the person itself) and DirectShow on Windows.
 */
internal object FfmpegMicrophone : HostMicrophone {
  const val RATE = 48_000

  private val os = System.getProperty("os.name").orEmpty()

  override fun open(onSamples: (ByteArray) -> Unit, onEnd: (String?) -> Unit): AutoCloseable {
    val ffmpeg = FfmpegCamera.ffmpeg() ?: throw IOException("recording needs ffmpeg on the PATH")
    val input =
      when {
        os.startsWith("Mac") -> listOf("-f", "avfoundation", "-i", ":0")
        os.startsWith("Windows") ->
          FfmpegCamera.dshowDevice(ffmpeg, "audio")?.let {
            listOf("-f", "dshow", "-i", "audio=$it")
          } ?: throw IOException("no microphone found")
        else -> listOf("-f", "pulse", "-i", "default")
      }
    val command =
      listOf(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin") +
        input +
        listOf("-vn", "-ac", "1", "-ar", "$RATE", "-f", "s16le", "pipe:1")
    val process = ProcessBuilder(command).start()
    val errors = StringBuilder()
    Thread(
        {
          runCatching {
            process.errorStream.bufferedReader().forEachLine {
              synchronized(errors) { if (errors.length < 2_000) errors.appendLine(it) }
            }
          }
        },
        "host-microphone-stderr",
      )
      .apply { isDaemon = true }
      .start()
    val closed = java.util.concurrent.atomic.AtomicBoolean()
    Thread(
        {
          runCatching {
            DataInputStream(process.inputStream.buffered()).use { input ->
              // 100 ms at a time.
              val chunk = ByteArray(RATE / 10 * 2)
              while (true) {
                try {
                  input.readFully(chunk)
                } catch (_: EOFException) {
                  break
                }
                onSamples(chunk.copyOf())
              }
            }
          }
          process.waitFor()
          onEnd(
            if (closed.get()) null
            else
              synchronized(errors) { errors.toString().trim() }
                .ifEmpty { "the microphone stopped" },
          )
        },
        "host-microphone",
      )
      .apply { isDaemon = true }
      .start()
    return AutoCloseable {
      closed.set(true)
      process.destroy()
    }
  }
}
