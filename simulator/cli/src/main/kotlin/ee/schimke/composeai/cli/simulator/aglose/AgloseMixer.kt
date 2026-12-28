package ee.schimke.composeai.cli.simulator.aglose

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * What the app's `AudioTrack`s play, as one sound of 48 kHz in stereo: apksim hands over each
 * track's samples by themselves, with the time at which they play.
 *
 * Nothing is made while no track plays, so that a listener with its own clock takes up the next
 * sound when it comes.
 */
internal class AgloseMixer(private val micros: () -> Long) {
  /** One write of a track: 16-bit little-endian PCM that starts to play at [presentedMicros]. */
  class Chunk(
    val track: Int,
    val rate: Int,
    val channels: Int,
    val presentedMicros: Long,
    val pcm: ByteArray,
  )

  /** 20 ms of the mix from the frame [at] on, interleaved. */
  class Block(val seq: Long, val at: Long, val samples: ShortArray, val rms: Double, val peak: Int)

  class Playing(val track: Int, val rate: Int, val channels: Int)

  /** Samples of a track from [start] on, in frames since the epoch. */
  private class Piece(val start: Long, val samples: ShortArray, var from: Int = 0) {
    val frames
      get() = samples.size / CHANNELS

    val end
      get() = start + frames
  }

  private class Track(val rate: Int, val channels: Int) {
    val pieces = ArrayDeque<Piece>()

    /** The frame after the last one queued. */
    var end = Long.MIN_VALUE

    /** How much later than it says the track is heard, since its samples came too late for that. */
    var late = 0L

    /**
     * Where the next output frame lies in the track's frames, from its last one, [left] and
     * [right].
     */
    var position = 1.0
    var left = 0
    var right = 0
  }

  private val tracks = HashMap<Int, Track>()
  private val blocks = ArrayDeque<Block>()

  /** The first frame not made yet. */
  private var made = due()
  private var heardUntil = made - HOLD

  /** The last block's number. */
  var seq = 0L
    private set

  /** Frames made since the start, and those among them that are not silence. */
  var frames = 0L
    private set

  var sounding = 0L
    private set

  /** The frame up to which the mix can be made by now, on the same clock as [Block.at]. */
  fun due(): Long = frame(micros()) - DELAY

  /** Whether something plays now. */
  @get:Synchronized
  val playing: Boolean
    get() = due() - heardUntil < HOLD

  @Synchronized
  fun offer(chunk: Chunk) {
    if (chunk.rate <= 0 || chunk.channels <= 0) return
    val count = chunk.pcm.size / (2 * chunk.channels)
    if (count == 0) return
    // Nobody may have asked for the mix in a long time, and the clock stood still with it.
    skipSilence(due())
    var track = tracks[chunk.track]
    if (track == null || track.rate != chunk.rate || track.channels != chunk.channels) {
      track = Track(chunk.rate, chunk.channels)
      tracks[chunk.track] = track
    }
    val says = frame(chunk.presentedMicros)
    var start = says + track.late
    if (track.end != Long.MIN_VALUE && abs(start - track.end) <= SLACK) {
      // The time of each write is an estimate; the track's samples follow each other.
      start = track.end
    } else {
      if (track.end == Long.MIN_VALUE || start - track.end > PAUSED) {
        track.late = 0
        start = says
      }
      // Earlier than what is queued: the track was flushed, and that is never played.
      while (track.pieces.lastOrNull()?.let { it.end > start } == true) {
        val last = track.pieces.removeLast()
        if (last.start < start) {
          val kept = ((start - last.start) * CHANNELS).toInt()
          if (last.from < kept)
            track.pieces += Piece(last.start, last.samples.copyOf(kept), last.from)
        }
      }
      track.position = 1.0
    }
    if (start < made) {
      track.late += made - start
      start = made
    }
    val samples = resampled(track, chunk.pcm, count)
    if (samples.isEmpty()) return
    val piece = Piece(start, samples)
    if (piece.end - made > MOST) return
    track.pieces += piece
    track.end = piece.end
  }

  /** [count] frames of [pcm] at 48 kHz in stereo, going on where the track's last ones ended. */
  private fun resampled(track: Track, pcm: ByteArray, count: Int): ShortArray {
    fun sample(frame: Int, channel: Int): Int {
      val at = (frame * track.channels + minOf(channel, track.channels - 1)) * 2
      return (pcm[at].toInt() and 0xff) or (pcm[at + 1].toInt() shl 8)
    }
    val step = track.rate / RATE.toDouble()
    // Position 0 is the last frame of the write before, and [count] the last of this one.
    val size = if (track.position > count) 0 else ((count - track.position) / step).toInt() + 1
    val out = ShortArray(size * CHANNELS)
    var position = track.position
    for (i in 0 until size) {
      position = track.position + i * step
      val before = position.toInt().coerceAtMost(count)
      val part = position - before
      for (channel in 0 until CHANNELS) {
        val a =
          if (before == 0) (if (channel == 0) track.left else track.right)
          else sample(before - 1, channel)
        val b = if (before < count) sample(before, channel) else a
        out[i * CHANNELS + channel] = (a + (b - a) * part).toInt().toShort()
      }
    }
    track.position = track.position + size * step - count
    track.left = sample(count - 1, 0)
    track.right = sample(count - 1, 1)
    return out
  }

  /** Makes the blocks that are due by now, and gives them. */
  @Synchronized
  fun advance(): List<Block> {
    val due = due()
    val new = ArrayList<Block>()
    while (made + BLOCK <= due) {
      if (made - heardUntil >= HOLD && skipSilence(due)) break
      mix()?.let(new::add)
      made += BLOCK
    }
    tracks.values.removeIf { it.pieces.isEmpty() && made - it.end > FORGOTTEN }
    for (block in new) {
      blocks += block
      if (blocks.size > KEPT) blocks.removeFirst()
    }
    return new
  }

  /** Goes on at [due] if nothing is left to play and the last sound is long over by then. */
  private fun skipSilence(due: Long): Boolean {
    if (due - heardUntil < HOLD || tracks.values.any { it.pieces.isNotEmpty() }) return false
    made = maxOf(made, due)
    return true
  }

  private fun mix(): Block? {
    val sum = IntArray(BLOCK * CHANNELS)
    var any = false
    for (track in tracks.values) {
      while (true) {
        val piece = track.pieces.firstOrNull() ?: break
        if (piece.start >= made + BLOCK) break
        any = true
        var at = ((piece.start - made) * CHANNELS + piece.from).toInt()
        while (piece.from < piece.samples.size && at < sum.size) {
          sum[at++] += piece.samples[piece.from++].toInt()
        }
        if (piece.from < piece.samples.size) break
        track.pieces.removeFirst()
      }
    }
    if (any) heardUntil = made + BLOCK else if (made - heardUntil >= HOLD) return null
    var squares = 0.0
    var peak = 0
    val samples =
      ShortArray(sum.size) {
        val sample = sum[it].coerceIn(-32768, 32767)
        squares += sample.toDouble() * sample
        peak = maxOf(peak, abs(sample))
        sample.toShort()
      }
    frames += BLOCK
    sounding +=
      (0 until BLOCK).count {
        abs(samples[it * 2].toInt()) > QUIET || abs(samples[it * 2 + 1].toInt()) > QUIET
      }
    return Block(++seq, made, samples, sqrt(squares / samples.size) / 32768, peak)
  }

  /** The blocks after [since], oldest first, that fit in [bytes]: one at least. */
  @Synchronized
  fun after(since: Long, bytes: Int): List<Block> =
    blocks.filter { it.seq > since }.take(maxOf(1, bytes / BLOCK_BYTES))

  /** The loudest of the last 100 ms, 0 to 1 of full scale: its RMS and its peak. */
  @Synchronized
  fun level(): Pair<Double, Double> {
    if (!playing) return 0.0 to 0.0
    val last = blocks.takeLast(5)
    return (last.maxOfOrNull { it.rms } ?: 0.0) to (last.maxOfOrNull { it.peak } ?: 0) / 32768.0
  }

  /** The tracks with something left to play. */
  @Synchronized
  fun tracks(): List<Playing> =
    tracks
      .filterValues { it.pieces.isNotEmpty() }
      .map { (id, it) ->
        Playing(id, it.rate, it.channels)
      }

  /** The app has ended, and what it had queued with it. */
  @Synchronized
  fun clear() {
    tracks.clear()
  }

  companion object {
    const val RATE = 48_000
    const val CHANNELS = 2

    /** Frames of a block: 20 ms. */
    const val BLOCK = RATE / 50
    const val BLOCK_BYTES = BLOCK * CHANNELS * 2

    /** A sample louder than this is not silence: about -66 dB. */
    private const val QUIET = 16

    /** How long after its time a block is made, for the writes of that time to be here. */
    private const val DELAY = RATE * 6L / 100

    /** As far as a write may lie from the end of the one before and still follow it. */
    private const val SLACK = RATE * 4L / 100

    /** A track with nothing to play for this long starts anew. */
    private const val PAUSED = RATE / 2L

    /** Silence that is still part of the sound, as between two notes. */
    private const val HOLD = RATE * 3L / 10

    private const val FORGOTTEN = RATE * 10L

    /** The most that is kept of what a track wrote ahead: a minute. */
    private const val MOST = RATE * 60L

    /** Blocks kept for a listener: 2 s. */
    private const val KEPT = 100

    /** The time as a frame's number. */
    private fun frame(micros: Long): Long = Math.floorDiv(micros * 6, 125L)

    /** Of full scale, in dB; null for silence. */
    fun decibels(level: Double): Double? =
      if (level < 1e-6) null else Math.round(200 * log10(level)) / 10.0
  }
}
