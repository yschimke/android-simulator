package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.DesktopSound
import ee.schimke.composeai.cli.simulator.desktop.HostSpeaker
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The app's sound (`audio`): what plays and how loud, its samples for a viewer elsewhere, a WAV
 * file of it, and this computer's speakers.
 *
 * apksim gives its samples to who listens and copies none otherwise, so this listens only from the
 * first question about them until nobody has asked for a while. On a Mac apksim has the speakers to
 * itself; elsewhere it has none, and [speaker] plays the same samples.
 */
internal class AgloseAudio(
  private val mode: String = MUTE,
  /** apksim plays what the app does on this computer, unless told not to. */
  private val native: Boolean = false,
  private val speaker: () -> HostSpeaker = { HostSpeaker(AgloseMixer.RATE, AgloseMixer.CHANNELS) },
  private val micros: () -> Long = { System.currentTimeMillis() * 1000 },
  private val idleMs: Long = IDLE_MS,
  private val app: () -> AgloseApp,
) {
  private var mixer = AgloseMixer(micros)
  private var feed: AutoCloseable? = null
  private var maker: Thread? = null
  private var recording: Wav? = null
  private var speakers: HostSpeaker? = null
  private var ended = false
  @Volatile private var askedAt = 0L
  @Volatile private var muted = !audible()

  /** The app runs, for the first time or again. */
  @Synchronized
  fun started() {
    if (feed != null) {
      hangUp()
      mixer.clear()
    }
    if (native && mode == HOST && muted)
      runCatching { app().command("audio mute") }.onFailure(::complain)
    if (recording != null || plays()) runCatching { listen() }.onFailure { complain(it) }
  }

  /** Records from the app's start on: `--audio-record`. */
  @Synchronized
  fun record(file: File) {
    recording = Wav(file.absoluteFile, mixer.due())
  }

  @Synchronized
  fun close() {
    ended = true
    hangUp()
    recording?.close()
    recording = null
    speakers?.close()
    speakers = null
  }

  /** Whether a person hears the app at all: here, or from the shell that pulls its sound. */
  private fun audible() = mode == HOST || mode == SHELL

  private fun plays() = mode == HOST && !native && !muted

  private fun complain(why: Throwable) = System.err.println("aglose-bridge: sound: ${why.message}")

  private fun hangUp() {
    runCatching { feed?.close() }
    feed = null
  }

  /** Has the app's samples come, and the thread that mixes them run. */
  private fun listen() {
    askedAt = System.nanoTime()
    if (feed == null) feed = app().sound { mixer.offer(it) }
    if (maker == null) maker = thread(isDaemon = true, name = "aglose-sound") { make() }
  }

  private fun make() {
    while (true) {
      Thread.sleep(TICK_MS)
      val blocks = mixer.advance()
      synchronized(this) {
        val wanted = !ended && (recording != null || plays())
        if (!wanted && (System.nanoTime() - askedAt) / 1_000_000 > idleMs || ended) {
          hangUp()
          maker = null
          return
        }
        for (block in blocks) {
          recording?.let { wav ->
            runCatching { wav.write(block) }
              .onFailure {
                complain(it)
                wav.close()
                recording = null
              }
          }
          if (plays()) (speakers ?: speaker().also { speakers = it }).play(bytes(listOf(block)))
        }
      }
    }
  }

  @Synchronized
  fun handle(request: JsonObject): JsonObject {
    check(mode != NONE) { "audio: unsupported here: the app was launched with --audio $NONE" }
    if (request.boolean("pull") == true) return pull(request)
    request.boolean("mute")?.let {
      // Without the speakers there is nothing to mute, as the launch asked.
      muted = it || !audible()
      if (native && mode == HOST) app().command(if (it) "audio mute" else "audio on")
    }
    var made: Wav? = null
    if ("record" in request) {
      val to = request["record"]
      recording?.close()
      made = recording
      recording = null
      val path = (to as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
      if (path.isNotEmpty()) {
        made = null
        recording = Wav(File(path).absoluteFile, mixer.due())
      }
    }
    listen()
    val (rms, peak) = mixer.level()
    return buildJsonObject {
      put("mode", if (mode == SHELL) HOST else mode)
      put("muted", muted)
      put("hostOutput", if (native || mode == SHELL) audible() else speakers?.open == true)
      put("hostUnavailableReason", speakers?.unavailable)
      put("playing", mixer.playing)
      put("totalFramesPlayed", mixer.frames)
      put("nonSilentFrames", mixer.sounding)
      put("rmsDb", AgloseMixer.decibels(rms))
      put("peakDb", AgloseMixer.decibels(peak))
      put("recording", recording?.file?.path?.let(::JsonPrimitive) ?: JsonNull)
      made?.let {
        putJsonObject("recorded") {
          put("path", it.file.path)
          put("sampleRate", AgloseMixer.RATE)
          put("channels", AgloseMixer.CHANNELS)
          put("dataBytes", it.size)
        }
      }
      putJsonArray("activeTracks") {
        for (track in mixer.tracks()) addJsonObject {
          put("id", track.track)
          put("sampleRate", track.rate)
          put("channels", track.channels)
        }
      }
    }
  }

  /** The simulator's own `pull`: a viewer's next samples, after those of `sinceSeq`. */
  private fun pull(request: JsonObject): JsonObject {
    listen()
    val since = (request["sinceSeq"] as? JsonPrimitive)?.longOrNull ?: -1
    val wanted = request.boolean("pcm") == true && since >= 0
    val most = (request.int("maxBytes") ?: PULL_BYTES).coerceIn(4096, 4 * PULL_BYTES)
    val blocks = if (wanted) mixer.after(since, most) else emptyList()
    return buildJsonObject {
      put("muted", muted)
      put("playing", mixer.playing)
      put("level", loudness(mixer.level().first))
      put("seq", blocks.lastOrNull()?.seq ?: mixer.seq)
      put("sampleRate", AgloseMixer.RATE)
      put("channels", AgloseMixer.CHANNELS)
      if (blocks.isNotEmpty()) {
        put("pcmBase64", Base64.getEncoder().encodeToString(bytes(blocks)))
      }
    }
  }

  /**
   * A WAV file of the mix from the frame [start] on, with the silence between sounds as long as it
   * was. Its header is right after every write, so that what is there always plays.
   */
  private class Wav(val file: File, private val start: Long) : AutoCloseable {
    private val out: RandomAccessFile
    var size = 0L
      private set

    init {
      file.parentFile?.mkdirs()
      out = RandomAccessFile(file, "rw")
      out.setLength(0)
      out.write(header(0))
    }

    fun write(block: AgloseMixer.Block) {
      val pcm = bytes(block.samples)
      // What is skipped here reads as zeros, which is silence, and takes no room on most disks.
      val at = maxOf(size, (block.at - start) * AgloseMixer.CHANNELS * 2)
      out.seek(HEADER + at)
      out.write(pcm)
      size = at + pcm.size
      out.seek(0)
      out.write(header(size.coerceAtMost(Int.MAX_VALUE - 36L).toInt()))
    }

    override fun close() = out.close()

    private fun header(size: Int): ByteArray {
      val frame = AgloseMixer.CHANNELS * 2
      return ByteBuffer.allocate(HEADER.toInt())
        .order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray())
        .putInt(36 + size)
        .put("WAVEfmt ".toByteArray())
        .putInt(16)
        .putShort(1)
        .putShort(AgloseMixer.CHANNELS.toShort())
        .putInt(AgloseMixer.RATE)
        .putInt(AgloseMixer.RATE * frame)
        .putShort(frame.toShort())
        .putShort(16)
        .put("data".toByteArray())
        .putInt(size)
        .array()
    }
  }

  companion object {
    val FIELDS: Map<String, Set<String>> =
      mapOf("audio" to setOf("pull", "sinceSeq", "pcm", "maxBytes", "mute", "record"))

    const val FLAG = "--audio"
    const val RECORD = "--audio-record"
    const val HOST = "host"
    const val MUTE = "mute"
    const val NONE = "none"
    val MODES = listOf(HOST, MUTE, NONE)

    /** As [HOST], where the desktop window around the bridge is what plays: [DesktopSound]. */
    const val SHELL = "shell"

    private const val TICK_MS = 20L
    private const val HEADER = 44L
    private const val PULL_BYTES = 65_536
    private const val IDLE_MS = 10_000L

    /** apksim's own options for [mode], where it has this computer's speakers ([native]) or not. */
    fun options(mode: String, native: Boolean): List<String> =
      when {
        mode == NONE -> listOf(FLAG, "off")
        native && mode != HOST -> listOf(FLAG, "mute")
        else -> emptyList()
      }

    /** For a meter, 0 to 1, as the simulator's: from -55 dB to -3. */
    private fun loudness(rms: Double): Double {
      val decibels = AgloseMixer.decibels(rms) ?: return 0.0
      return Math.round(((decibels + 55) / 52).coerceIn(0.0, 1.0) * 1000) / 1000.0
    }

    private fun bytes(samples: ShortArray): ByteArray =
      ByteBuffer.allocate(samples.size * 2)
        .order(ByteOrder.LITTLE_ENDIAN)
        .also { it.asShortBuffer().put(samples) }
        .array()

    private fun bytes(blocks: List<AgloseMixer.Block>): ByteArray =
      blocks.map { bytes(it.samples) }.reduce(ByteArray::plus)

    /** One line of apksim's `audiowatch`, or null for one that has no samples. */
    fun chunk(line: String): AgloseMixer.Chunk? {
      val words = line.split(' ')
      if (words.size != 6 || words[0] != "u") return null
      return try {
        AgloseMixer.Chunk(
          track = words[2].toInt(),
          rate = words[3].toInt(),
          channels = words[4].toInt(),
          presentedMicros = words[1].toLong(),
          pcm = Base64.getDecoder().decode(words[5]),
        )
      } catch (e: IllegalArgumentException) {
        throw IOException("not a line of audiowatch: ${line.take(80)}", e)
      }
    }
  }
}
