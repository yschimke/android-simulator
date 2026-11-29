package ee.schimke.composeai.simulator.launch

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Lines from a stream an app writes, each held to [maxBytes]: `readLine()` would hold a line of any
 * length, so an app printing a gigabyte without a newline would cost the host that much heap, and
 * nothing of the app's own.
 */
internal object BoundedLines {
  /**
   * Reads [input] to its end, a line at a time, into [onLine]. A line longer than [maxBytes] is cut
   * there and the rest of it skipped when [truncate]; otherwise reading stops and this returns
   * false, for a channel where a line that long is not one the app was meant to send.
   */
  fun read(
    input: InputStream,
    maxBytes: Int,
    truncate: Boolean,
    onLine: (String) -> Unit,
  ): Boolean {
    val line = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var skipping = false
    while (true) {
      val n = input.read(buffer)
      if (n < 0) break
      var start = 0
      for (i in 0 until n) {
        if (buffer[i] != NEWLINE) continue
        if (!skipping) {
          line.write(buffer, start, i - start)
          if (line.size() > maxBytes) {
            if (!truncate) return false
          }
          onLine(line.take(maxBytes))
        }
        line.reset()
        skipping = false
        start = i + 1
      }
      if (!skipping && start < n) {
        line.write(buffer, start, n - start)
        if (line.size() > maxBytes) {
          if (!truncate) return false
          onLine(line.take(maxBytes))
          line.reset()
          skipping = true
        }
      }
    }
    if (!skipping && line.size() > 0) onLine(line.take(maxBytes))
    return true
  }

  private fun ByteArrayOutputStream.take(max: Int): String {
    val bytes = toByteArray()
    return String(bytes, 0, minOf(bytes.size, max), Charsets.UTF_8)
  }

  private const val NEWLINE = '\n'.code.toByte()
}
