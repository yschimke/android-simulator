package ee.schimke.composeai.simulator.launch

import kotlin.test.Test
import kotlin.test.assertEquals

class StderrTailTest {
  @Test
  fun aShortOutputIsKeptAsItIs() {
    val tail = StderrTail(lines = 3)
    listOf("a", "b").forEach(tail::add)
    assertEquals(listOf("a", "b"), tail.lines())
  }

  @Test
  fun theExceptionALongTracePushedOutIsKeptAheadOfTheTail() {
    val tail = StderrTail(lines = 3)
    tail.add("java.lang.IllegalStateException: boom")
    repeat(10) { tail.add("\tat f$it(F.kt)") }
    tail.add("\t... 6 more")
    assertEquals(
      listOf(
        "java.lang.IllegalStateException: boom",
        StderrTail.ELLIPSIS,
        "\tat f8(F.kt)",
        "\tat f9(F.kt)",
        "\t... 6 more",
      ),
      tail.lines(),
    )
  }

  @Test
  fun causesKeepTheirOrderAndOnlyTheNewestHeadlinesStay() {
    val tail = StderrTail(lines = 2, headlines = 3)
    tail.add("started")
    tail.add("E1: first")
    tail.add("\tat a(A)")
    tail.add("Caused by: E2: second")
    tail.add("\tat b(B)")
    tail.add("\tat c(C)")
    tail.add("\tat d(D)")
    assertEquals(
      listOf(
        "E1: first",
        StderrTail.ELLIPSIS,
        "Caused by: E2: second",
        StderrTail.ELLIPSIS,
        "\tat c(C)",
        "\tat d(D)",
      ),
      tail.lines(),
    )
  }

  @Test
  fun framesAreIndentedStackLinesOnly() {
    assertEquals(true, StderrTail.isFrame("\tat x.y(Z.java:1)"))
    assertEquals(true, StderrTail.isFrame("\t... 6 more"))
    assertEquals(false, StderrTail.isFrame("at the start"))
    assertEquals(false, StderrTail.isFrame("Caused by: java.lang.Error"))
  }
}
