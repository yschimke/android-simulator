package ee.schimke.composeai.cli.simulator.desktop

import java.util.concurrent.LinkedBlockingQueue
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.SourceDataLine
import kotlin.concurrent.thread

/**
 * This computer's speakers, for 16-bit little-endian PCM of one rate. The line is opened at the
 * first [play] and written to from a thread of its own, so that no caller waits for it.
 */
internal class HostSpeaker(
  private val rate: Int,
  private val channels: Int,
  private val line: (AudioFormat, Int) -> SourceDataLine = ::hostLine,
) : AutoCloseable {
  private val queue = LinkedBlockingQueue<ByteArray>()
  private var player: Thread? = null
  @Volatile private var closed = false

  /** Whether the speakers were there, and why not. */
  @Volatile
  var open = false
    private set

  @Volatile
  var unavailable: String? = null
    private set

  fun play(pcm: ByteArray) {
    if (closed || unavailable != null) return
    // The line's clock runs behind the app's: what is too much to catch up with is left out.
    if (queue.sumOf { it.size } > rate * channels * 2 * MOST_MS / 1000) queue.clear()
    queue += pcm
    if (player == null) player = thread(isDaemon = true, name = "host-speaker") { run() }
  }

  private fun run() {
    val format = AudioFormat(rate.toFloat(), 16, channels, true, false)
    val out =
      try {
        line(format, rate * channels * 2 * LINE_MS / 1000).apply { start() }
      } catch (e: LineUnavailableException) {
        return gone(e)
      } catch (e: IllegalArgumentException) {
        return gone(e)
      } catch (e: SecurityException) {
        return gone(e)
      }
    open = true
    try {
      while (true) {
        val pcm = queue.take()
        if (closed) break
        out.write(pcm, 0, pcm.size)
      }
    } catch (_: InterruptedException) {
      // Closed.
    } finally {
      open = false
      runCatching { out.close() }
    }
  }

  private fun gone(why: Exception) {
    unavailable = why.message ?: "$why"
    queue.clear()
  }

  override fun close() {
    closed = true
    player?.interrupt()
  }

  private companion object {
    const val LINE_MS = 120
    const val MOST_MS = 400

    fun hostLine(format: AudioFormat, bytes: Int): SourceDataLine =
      (AudioSystem.getLine(DataLine.Info(SourceDataLine::class.java, format)) as SourceDataLine)
        .apply { open(format, bytes) }
  }
}
