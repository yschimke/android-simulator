package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

val ScenarioRecordingsTest by testSuite {
  /** The scenario and its state unpack side by side, as the scenario names them. */
  test("unpacks the scenario and its state") {
    val p = ScenarioRecordings.SCENARIO_PREFIX
    val st = ScenarioRecordings.STATE_PREFIX
    val scenario =
      ScenarioRecordings.unpack(
        recording(
          "/i/abc.png" to "not a scenario",
          "${st}login.state.yaml" to "prefs: {}\n",
          "${p}login.yaml" to "name: login\n",
          "$p../escape.yaml" to "ignored",
        ),
      )
    assertEquals("login.yaml", scenario.name)
    assertEquals("name: login\n", scenario.readText())
    assertEquals("prefs: {}\n", scenario.resolveSibling("login.state.yaml").readText())
    assertEquals(setOf("login.yaml", "login.state.yaml"), scenario.parentFile.list()!!.toSet())
    scenario.parentFile.deleteRecursively()
  }

  /** An app whose id ends in `.state` names its scenario `….state.yaml`: still the scenario. */
  test("a scenario may end in state") {
    val scenario =
      ScenarioRecordings.unpack(
        recording(
          "${ScenarioRecordings.SCENARIO_PREFIX}com.example.state.yaml" to "name: s\n",
          "${ScenarioRecordings.STATE_PREFIX}com.example.state.state.yaml" to "prefs: {}\n",
        ),
      )
    assertEquals("com.example.state.yaml", scenario.name)
    assertEquals("prefs: {}\n", scenario.resolveSibling("com.example.state.state.yaml").readText())
    scenario.parentFile.deleteRecursively()
  }

  test("a recording without a scenario is an error") {
    assertFailsWith<IllegalStateException> { ScenarioRecordings.unpack(recording()) }
  }

  test("any other file is the scenario") {
    val yaml = File("scenario.yaml")
    assertSame(yaml, ScenarioRecordings.scenarioFile(yaml))
  }
}

private fun recording(vararg assets: Pair<String, String>): ByteArray {
  val out = ByteArrayOutputStream()
  val recorder = RcStreamRecorder(sink = { out.write(it) }, meta = emptyMap())
  for ((url, text) in assets) {
    recorder.asset(0, url, "application/yaml", text.encodeToByteArray())
  }
  recorder.finish(0)
  return out.toByteArray()
}
