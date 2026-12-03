package ee.schimke.composeai.simulator.launch

/**
 * The last [lines] lines a simulator JVM wrote to stderr, for saying why it ended — and, from
 * before them, up to [headlines] of the lines that were not stack frames.
 *
 * A crash's stack trace is longer than the tail: a Compose app's runs past 60 frames, and keeping
 * only the newest lines kept its frames but dropped the line that named the exception. The lines
 * pushed out of the tail that name what was thrown (`java.lang.IllegalStateException: …`, `Caused
 * by: …`) are kept, in order, ahead of the tail, with `…` where frames were left out.
 */
internal class StderrTail(private val lines: Int, private val headlines: Int = 8) {
  private val tail = ArrayDeque<String>()
  private val earlier = ArrayDeque<String>()
  private var skipped = false

  @Synchronized
  fun add(line: String) {
    if (tail.size == lines) {
      val dropped = tail.removeFirst()
      if (isFrame(dropped)) {
        skipped = true
      } else {
        if (skipped && earlier.isNotEmpty() && earlier.last() != ELLIPSIS) keep(ELLIPSIS)
        skipped = false
        keep(dropped)
      }
    }
    tail.addLast(line)
  }

  @Synchronized
  fun lines(): List<String> =
    earlier.toList() +
      (if (earlier.isNotEmpty() && skipped) listOf(ELLIPSIS) else emptyList()) +
      tail

  private fun keep(line: String) {
    earlier.addLast(line)
    while (earlier.size > headlines) earlier.removeFirst()
    if (earlier.firstOrNull() == ELLIPSIS) earlier.removeFirst()
  }

  internal companion object {
    const val ELLIPSIS = "\t…"

    /** A stack frame, or the `... n more` that ends a cause's frames. */
    fun isFrame(line: String): Boolean {
      val trimmed = line.trimStart()
      return line != trimmed &&
        (trimmed.startsWith("at ") || trimmed.startsWith("... ") || trimmed == "…")
    }
  }
}
