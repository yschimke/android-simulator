package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.rcplayer.editstream.RcStreamRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ScenarioRecordingsTest {
  private fun recording(vararg assets: Pair<String, String>): ByteArray {
    val out = ByteArrayOutputStream()
    val recorder = RcStreamRecorder(sink = { out.write(it) }, meta = emptyMap())
    for ((url, text) in assets) {
      recorder.asset(0, url, "application/yaml", text.encodeToByteArray())
    }
    recorder.finish(0)
    return out.toByteArray()
  }

  /** The scenario and its state unpack side by side, as the scenario names them. */
  @Test
  fun unpacksTheScenarioAndItsState() {
    val p = ScenarioRecordings.SCENARIO_PREFIX
    val scenario =
      ScenarioRecordings.unpack(
        recording(
          "/i/abc.png" to "not a scenario",
          "${p}login.state.yaml" to "prefs: {}\n",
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

  @Test
  fun aRecordingWithoutAScenarioIsAnError() {
    assertFailsWith<IllegalStateException> { ScenarioRecordings.unpack(recording()) }
  }

  @Test
  fun anyOtherFileIsTheScenario() {
    val yaml = File("scenario.yaml")
    assertSame(yaml, ScenarioRecordings.scenarioFile(yaml))
  }
}
