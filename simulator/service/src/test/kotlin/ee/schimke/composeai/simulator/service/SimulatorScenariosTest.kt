package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What a hosted scenario is held to before and while it runs. */
val SimulatorScenariosTest by testSuite {
  test("groups that include each other many times over fail at the step budget, quickly") {
    // Each group is two of the one before: 2^30 steps if expanded in full.
    val groups =
      (1..30).joinToString(",") {
        """"g$it": [{"include": "g${it - 1}"}, {"include": "g${it - 1}"}]"""
      }
    val text = """{"groups": {"g0": [{"cmd": "info"}], $groups}, "steps": [{"include": "g30"}]}"""
    val started = System.nanoTime()
    val e = assertFailsWith<SimulatorScenarios.Invalid> { SimulatorScenarios.parse(text) }
    assertTrue("${SimulatorScenarios.MAX_STEPS}" in e.message!!, e.message)
    assertTrue(System.nanoTime() - started < 5_000_000_000, "refused before it was built")
  }

  test("past its deadline a run stops, and a sleep is cut to what is left") {
    val deadline = System.currentTimeMillis() + 300
    val sent = mutableListOf<String>()
    val transport =
      object : ScenarioRunner.Transport {
        override fun awaitReady(expectedDevices: Int, timeoutMs: Long) = Unit

        override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
          sent += (command["cmd"] as JsonPrimitive).content
          return JsonObject(mapOf("ok" to JsonPrimitive(true)))
        }

        override fun events(): List<JsonObject> = emptyList()

        override fun close() = Unit
      }
    val spec =
      ScenarioRunner.parseScenario(
        """{"steps": [{"cmd": "info"}, {"sleep": 60000}, {"cmd": "info"}, {"cmd": "info"}]}""",
        files = false,
      )
    val dir = Files.createTempDirectory("scenario").toFile()
    val started = System.nanoTime()
    val report =
      ScenarioRunner.execute(
        spec,
        dir,
        transport,
        remainingMillis = { deadline - System.currentTimeMillis() },
      )
    assertTrue(System.nanoTime() - started < 5_000_000_000, "the minute's sleep was cut")
    assertEquals(listOf("info"), sent, "nothing after the deadline")
    assertTrue("out of time" in report.steps.last().error.orEmpty(), "${report.steps}")
    dir.deleteRecursively()
  }

  test("groups of nothing that include each other many times over are refused too") {
    // No steps at all, but 2^40 includes to follow.
    val groups =
      (1..40).joinToString(",") {
        """"g$it": [{"include": "g${it - 1}"}, {"include": "g${it - 1}"}]"""
      }
    val text = """{"groups": {"g0": [], $groups}, "steps": [{"include": "g40"}]}"""
    val started = System.nanoTime()
    val e = assertFailsWith<SimulatorScenarios.Invalid> { SimulatorScenarios.parse(text) }
    assertTrue("includes" in e.message!!, e.message)
    assertTrue(System.nanoTime() - started < 5_000_000_000, "refused before it was walked")
  }

  test("a last sleep the deadline cuts short fails the run") {
    val transport =
      object : ScenarioRunner.Transport {
        override fun awaitReady(expectedDevices: Int, timeoutMs: Long) = Unit

        override fun send(command: JsonObject, timeoutMs: Long) =
          JsonObject(mapOf("ok" to JsonPrimitive(true)))

        override fun events(): List<JsonObject> = emptyList()

        override fun close() = Unit
      }
    val spec = ScenarioRunner.parseScenario("""{"steps": [{"sleep": 10000}]}""", files = false)
    val dir = Files.createTempDirectory("scenario").toFile()
    val deadline = System.currentTimeMillis() + 100
    val report =
      ScenarioRunner.execute(
        spec,
        dir,
        transport,
        remainingMillis = { deadline - System.currentTimeMillis() },
      )
    assertTrue(!report.passed, "${report.steps}")
    assertTrue("out of time" in report.steps.single().error.orEmpty(), "${report.steps}")
    dir.deleteRecursively()
  }
}
