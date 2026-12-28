package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.io.File
import java.io.PipedReader
import java.io.PipedWriter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The process that a scenario's runner talks to, with a shell in the bridge's place. */
val AgloseScenarioTest by testSuite {
  test("requests go in as they come, lines come out, and the end of them ends the process") {
    val writer = PipedWriter()
    val reader = PipedReader(writer)
    val lines = CopyOnWriteArrayList<String>()
    val shell = "echo ready; while read -r l; do echo \"got $" + "l\"; done; exit 3"
    val exit = CompletableFuture.supplyAsync {
      AgloseScenario.run(listOf("sh", "-c", shell), reader, lines::add)
    }
    fun await(line: String) {
      val giveUp = System.nanoTime() + 20_000_000_000
      while (line !in lines && System.nanoTime() < giveUp) Thread.sleep(5)
    }
    await("ready")
    writer.write("""{"cmd":"info"}""" + "\n")
    writer.flush()
    // Answered while the runner's side is still open.
    await("""got {"cmd":"info"}""")
    assertEquals(listOf("ready", """got {"cmd":"info"}"""), lines.toList())
    writer.close()
    assertEquals(3, exit.get(20, TimeUnit.SECONDS))
  }

  test("a process that ends by itself ends the run") {
    val exit = CompletableFuture.supplyAsync {
      AgloseScenario.run(listOf("sh", "-c", "exit 4"), PipedReader(PipedWriter()), {})
    }
    assertEquals(4, exit.get(20, TimeUnit.SECONDS))
  }

  test("a scenario with a step apksim lacks, or goldens, is the simulator's") {
    fun needs(steps: String): String? {
      val file = File.createTempFile("scenario", ".yaml").apply { deleteOnExit() }
      file.writeText("name: s\nsteps:\n$steps")
      return AgloseScenario.needsSimulator(ScenarioRunner.parseScenarioFile(file))
    }
    assertNull(needs("  - tap: { text: Go }\n  - cmd: posture\n    value: book\n"))
    assertContains(needs("  - tap: { text: Go }\n  - cmd: splash\n").orEmpty(), "`splash`")
    assertContains(
      needs("  - tap: { text: Go }\n    expect:\n      frame: { matchesGolden: a }\n").orEmpty(),
      "goldens",
    )
  }

  test("a scenario's own state files come before the command line's, which win") {
    assertEquals(
      listOf("--state", "a.yaml", "--state", "b.yaml", "app.apk", "--state", "c.yaml"),
      AgloseScenario.withState(
        listOf("app.apk", "--state", "c.yaml"),
        listOf(File("a.yaml"), File("b.yaml")),
      ),
    )
    assertEquals(listOf("app.apk"), AgloseScenario.withState(listOf("app.apk"), emptyList()))
  }
}
