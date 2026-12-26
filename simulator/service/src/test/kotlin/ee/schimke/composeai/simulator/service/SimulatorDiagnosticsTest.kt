package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val SimulatorDiagnosticsTest by testSuite {
  test("a failures diagnostics keep what was thrown past a long trace") {
    val lines =
      listOf("simulator ended: exit 1", "last measured memory: 455 MB") +
        "java.lang.IllegalStateException: boom" +
        (1..60).map { "\tat f$it(F.kt)" } +
        "Caused by: java.lang.Error: root" +
        (1..10).map { "\tat g$it(G.kt)" } +
        "\t... 6 more"

    val kept = condenseDiagnostics(lines, 8)

    assertEquals(
      listOf(
        "simulator ended: exit 1",
        "last measured memory: 455 MB",
        "java.lang.IllegalStateException: boom",
        "Caused by: java.lang.Error: root",
        "\tat g8(G.kt)",
        "\tat g9(G.kt)",
        "\tat g10(G.kt)",
        "\t... 6 more",
      ),
      kept,
    )
    assertEquals(lines.take(5), condenseDiagnostics(lines.take(5), 8))
  }

  test("log lines before a short crash do not push it out") {
    val lines =
      listOf("simulator ended: exit 1", "last measured memory: 455 MB") +
        (1..50).map { "log $it" } +
        "java.lang.IllegalStateException: boom" +
        "\tat f1(F.kt)" +
        "\tat f2(F.kt)"

    val kept = condenseDiagnostics(lines, 42)

    assertEquals(42, kept.size)
    assertEquals(lines.take(2), kept.take(2))
    assertEquals(lines.takeLast(40), kept.drop(2))
  }
}
