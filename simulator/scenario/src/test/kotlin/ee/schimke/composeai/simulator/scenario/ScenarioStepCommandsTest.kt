package ee.schimke.composeai.simulator.scenario

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class ScenarioStepCommandsTest {

  private fun commands(yaml: String): List<JsonObject> =
    ScenarioRunner.buildCommandsForStep(ScenarioRunner.parseYamlObject(yaml), null)

  private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

  @Test
  fun aTextStepTypesItsTextOnce() {
    val sent = commands("text: user1@test.com")
    assertEquals(listOf("text"), sent.map { it.str("cmd") })
    assertEquals("user1@test.com", sent.single().str("text"))
  }

  @Test
  fun aTextStepWithOptionsIsOneCommand() {
    val sent = commands("text:\n  text: password\n  replace: true")
    assertEquals(1, sent.size)
    assertEquals("true", sent.single().str("replace"))
  }

  @Test
  fun aKeyStepPressesItsKeyOnce() {
    assertEquals(listOf("key"), commands("key: ENTER").map { it.str("cmd") })
    assertEquals(listOf("key"), commands("key:\n  key: ENTER").map { it.str("cmd") })
  }
}
