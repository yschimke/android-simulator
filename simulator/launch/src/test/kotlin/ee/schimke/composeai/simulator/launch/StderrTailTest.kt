package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val StderrTailTest by testSuite {
  test("a short output is kept as it is") {
    val tail = StderrTail(lines = 3)
    listOf("a", "b").forEach(tail::add)
    assertEquals(listOf("a", "b"), tail.lines())
  }

  test("the exception a long trace pushed out is kept ahead of the tail") {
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

  test("causes keep their order and only the newest headlines stay") {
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

  test("frames are indented stack lines only") {
    assertEquals(true, StderrTail.isFrame("\tat x.y(Z.java:1)"))
    assertEquals(true, StderrTail.isFrame("\t... 6 more"))
    assertEquals(false, StderrTail.isFrame("at the start"))
    assertEquals(false, StderrTail.isFrame("Caused by: java.lang.Error"))
  }
}
