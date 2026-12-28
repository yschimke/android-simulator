package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.FfmpegCamera
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * What the device's microphone hears (`microphone`): silence, a tone, a sound file or a person's
 * own microphone, whose samples a browser's page or the desktop window sends. apksim says when an
 * app records and takes the samples ([AgloseApp.microphone]); this tells the same as an [event], so
 * that the person is asked only then, and makes the tone and the file's sound while an app records.
 */
internal class AgloseMicrophone(
  /** Whether the app was started with a microphone, which a build from before [LIVE] cannot be. */
  private val present: Boolean,
  private val event: (JsonObject) -> Unit,
  private val decode: (File) -> ShortArray = ::decoded,
  private val closeMs: Long = CLOSE_MS,
  private val app: () -> AgloseApp,
) {
  /** apksim's end of it. */
  interface Line : AutoCloseable {
    /** 16-bit little-endian PCM of one channel, heard after what was sent before. */
    fun send(rate: Int, pcm: ByteArray)

    /** Nothing more follows for now: silence once what was sent has been heard. */
    fun end()
  }

  /** A sound that is made here: its sample at a time since it was asked for, at [RATE]. */
  private class Source(
    val name: String,
    val tone: Double? = null,
    val clip: ShortArray? = null,
    val loop: Boolean = true,
  ) {
    val began: Long = System.nanoTime()

    fun sample(at: Long): Short =
      when {
        clip != null -> if (loop) clip[(at % clip.size).toInt()] else clip.getOrElse(at) { 0 }
        tone != null -> (sin(2 * PI * tone * at / RATE) * 0.5 * Short.MAX_VALUE).toInt().toShort()
        else -> 0
      }

    private inline fun ShortArray.getOrElse(at: Long, other: () -> Short): Short =
      if (at < size) this[at.toInt()] else other()
  }

  private var line: Line? = null
  /** Which one [line] is. */
  private var lineId = 0
  private var source = SILENCE
  private var maker: Thread? = null
  /** While a person's own is heard: how much of it came, and until when it lasts. */
  private var live = false
  private var liveNanos = 0L
  private var liveUntil = 0L
  private var recording = false
  private var announced = false
  private var closed = false

  /** The app runs, for the first time or again. */
  @Synchronized
  fun started() {
    if (!present || closed) return
    hangUp()
    val now = ++lineId
    runCatching {
      // A line that was hung up may still bring apksim's word.
      line = app().microphone { on -> synchronized(this) { if (now == lineId) recorded(on) } }
    }
      .onFailure { System.err.println("aglose-bridge: microphone: ${it.message}") }
  }

  @Synchronized
  fun close() {
    closed = true
    hangUp()
  }

  private fun hangUp() {
    lineId++
    runCatching { line?.close() }
    line = null
    recorded(false)
  }

  private fun recorded(on: Boolean) {
    if (recording == on) return
    recording = on
    if (on) {
      make()
      announce(true)
    } else {
      // An app that stops to start again, as a voice note's level check does, is one recording.
      thread(isDaemon = true, name = "aglose-microphone-idle") {
        Thread.sleep(closeMs)
        synchronized(this) { if (!recording) announce(false) }
      }
    }
  }

  private fun announce(open: Boolean) {
    if (announced == open) return
    announced = open
    event(
      buildJsonObject {
        put("event", "microphone")
        put("state", if (open) "open" else "closed")
      },
    )
  }

  /** Sends what [source] sounds like for as long as it is heard, a tenth of a second at a time. */
  private fun make() {
    if (maker != null || !makes()) return
    maker =
      thread(isDaemon = true, name = "aglose-microphone") {
        var next = System.nanoTime()
        while (true) {
          synchronized(this) {
            if (!makes()) {
              maker = null
              if (!live) runCatching { line?.end() }
              return@thread
            }
            val from = (next - source.began).coerceAtLeast(0) / 1_000 * RATE / 1_000_000
            val piece = ShortArray(RATE / 10) { source.sample(from + it) }
            runCatching { line?.send(RATE, bytes(piece)) }
          }
          next += TimeUnit.MILLISECONDS.toNanos(100)
          Thread.sleep(((next - System.nanoTime()) / 1_000_000).coerceAtLeast(0))
        }
      }
  }

  private fun makes() = recording && !live && line != null && source !== SILENCE

  fun handle(request: JsonObject): JsonObject {
    check(present) { "microphone: this build of apksim has none that a sound can be sent to" }
    // Before the lock: a long file takes ffmpeg a while.
    val clip =
      request
        .string("audio")
        ?.ifEmpty { null }
        ?.let { path ->
          val file = File(path).absoluteFile
          require(file.isFile) { "microphone: no such file: $file" }
          file to decode(file).also { require(it.isNotEmpty()) { "microphone: no sound in $file" } }
        }
    return synchronized(this) { answer(request, clip) }
  }

  private fun answer(request: JsonObject, clip: Pair<File, ShortArray>?): JsonObject {
    if ("samples" in request) {
      samples(request)
      // A feed sends many of these, and needs no more of an answer.
      if (request.keys.none { it == "audio" || it == "tone" || it == "live" }) {
        return buildJsonObject {
          put("source", LIVE)
          put("inUse", recording)
        }
      }
    }
    if (request.boolean("live") == false) endLive()
    if ("audio" in request) {
      put(
        clip?.let { (file, sound) ->
          Source(file.path, clip = sound, loop = request.boolean("loop") ?: true)
        } ?: SILENCE,
      )
    }
    if ("tone" in request) {
      val hertz = (request["tone"] as? JsonPrimitive)?.doubleOrNull
      require(hertz != null && hertz in 0.0..RATE / 2.0) { "tone is 0 to ${RATE / 2} Hz" }
      put(if (hertz == 0.0) SILENCE else Source("tone", tone = hertz))
    }
    return buildJsonObject {
      put("source", if (live) LIVE else source.name)
      if (live) {
        put("liveMs", liveNanos / 1_000_000)
        put("bufferedMs", (liveUntil - System.nanoTime()).coerceAtLeast(0) / 1_000_000)
      } else {
        source.tone?.let { put("tone", it) }
        source.clip?.let {
          put("durationMs", it.size * 1000L / RATE)
          put("loop", source.loop)
        }
      }
      put("inUse", recording)
      // apksim says whether anything records, not how many.
      put("recording", if (recording) 1 else 0)
    }
  }

  private fun put(new: Source) {
    source = new
    endLive()
    make()
  }

  private fun samples(request: JsonObject) {
    val rate = request.int("rate") ?: RATE
    require(rate in 8_000..192_000) { "rate is 8000 to 192000" }
    val base64 =
      ((request["samples"] as? JsonObject)?.get("base64") as? JsonPrimitive)?.contentOrNull
    val pcm = runCatching {
      Base64.getDecoder().decode(checkNotNull(base64))
    }
      .getOrElse { throw IllegalArgumentException("samples is {\"base64\": 16-bit PCM}") }
    if (!live) {
      live = true
      liveNanos = 0
    }
    val nanos = pcm.size / 2 * 1_000_000_000L / rate
    liveNanos += nanos
    liveUntil = maxOf(liveUntil, System.nanoTime()) + nanos
    try {
      line?.send(rate, pcm)
    } catch (e: IOException) {
      throw IOException("the app's microphone is gone: ${e.message}", e)
    }
  }

  /** The person's own stopped: back to what was heard before it. */
  private fun endLive() {
    if (!live) return
    live = false
    liveUntil = 0
    if (makes()) make() else runCatching { line?.end() }
  }

  companion object {
    /** The source's name, and apksim's `--mic` for a microphone that hears what is sent to it. */
    const val LIVE = "live"
    const val FLAG = "--mic"
    const val RATE = 48_000

    val FIELDS: Map<String, Set<String>> =
      mapOf("microphone" to setOf("tone", "audio", "loop", "samples", "rate", "live"))

    private const val CLOSE_MS = 1_000L
    private const val MAX_SECONDS = 600
    private val SILENCE = Source("silence")

    /** Whether the apksim that [launcher] starts takes sound for its microphone. */
    fun takes(launcher: File): Boolean = runCatching {
      "micwatch" in launcher.readText()
    }
      .getOrDefault(false)

    private fun bytes(samples: ShortArray): ByteArray =
      ByteBuffer.allocate(samples.size * 2)
        .order(ByteOrder.LITTLE_ENDIAN)
        .also { it.asShortBuffer().put(samples) }
        .array()

    /** [file] as one channel at [RATE], at most ten minutes of it, by the host's `ffmpeg`. */
    private fun decoded(file: File): ShortArray {
      val ffmpeg =
        checkNotNull(FfmpegCamera.ffmpeg()) { "microphone: `audio` needs ffmpeg on the PATH" }
      val errors = File.createTempFile("aglose-ffmpeg-", ".log")
      try {
        val process =
          ProcessBuilder(
              listOf(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-i", file.path) +
                listOf("-vn", "-t", "$MAX_SECONDS", "-ac", "1", "-ar", "$RATE", "-f", "s16le") +
                "pipe:1",
            )
            .redirectError(errors)
            .start()
        val pcm = process.inputStream.use { it.readBytes() }
        require(process.waitFor() == 0) {
          "microphone: not a sound that ffmpeg reads: ${errors.readText().trim().take(300)}"
        }
        return ShortArray(pcm.size / 2).also {
          ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
        }
      } finally {
        errors.delete()
      }
    }
  }
}
