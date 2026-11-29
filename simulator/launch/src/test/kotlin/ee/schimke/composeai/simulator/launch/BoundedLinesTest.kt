package ee.schimke.composeai.simulator.launch

import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BoundedLinesTest {
  private fun lines(text: String, max: Int, truncate: Boolean): Pair<Boolean, List<String>> {
    val seen = mutableListOf<String>()
    val fits = BoundedLines.read(text.byteInputStream(), max, truncate) { seen += it }
    return fits to seen
  }

  @Test
  fun `lines are split, the last one without a newline too`() {
    assertEquals(true to listOf("a", "bc", "d"), lines("a\nbc\nd", 10, truncate = false))
    assertEquals(true to listOf("a", ""), lines("a\n\n", 10, truncate = false))
  }

  @Test
  fun `a long line is cut and the rest of it skipped, when truncating`() {
    assertEquals(true to listOf("abc", "x"), lines("abcdefgh\nx\n", 3, truncate = true))
  }

  @Test
  fun `a long line ends the read, when not truncating`() {
    val (fits, seen) = lines("ok\nabcdefgh\nlater\n", 3, truncate = false)
    assertFalse(fits)
    assertEquals(listOf("ok"), seen)
  }

  @Test
  fun `a stream with no newline costs the cap, not its length`() {
    // A gigabyte with no newline: read through without holding it (audit H1).
    var left = 1L shl 30
    val endless =
      object : InputStream() {
        override fun read(): Int = if (left-- > 0) 'x'.code else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
          if (left <= 0) return -1
          val n = minOf(len.toLong(), left).toInt()
          b.fill('x'.code.toByte(), off, off + n)
          left -= n
          return n
        }
      }
    val seen = mutableListOf<String>()
    assertTrue(BoundedLines.read(endless, 1000, truncate = true) { seen += it })
    assertEquals(listOf("x".repeat(1000)), seen)
  }
}
