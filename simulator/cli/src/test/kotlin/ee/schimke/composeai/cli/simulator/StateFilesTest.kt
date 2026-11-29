package ee.schimke.composeai.cli.simulator

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class StateFilesTest {
  private fun file(name: String, text: String): File =
    File.createTempFile("state", name).apply {
      writeText(text)
      deleteOnExit()
    }

  @Test
  fun noFilesIsNoState() {
    assertNull(StateFiles.merge(emptyList()))
  }

  @Test
  fun yamlAndJsonLayerWithTheLastFileLast() {
    val base = file(".yaml", "name: base\nauth:\n  email: a@example.com\nbattery:\n  level: 80\n")
    val low = file(".json", """{"name":"low","battery":{"level":9},"pay":{"readyToPay":false}}""")
    val merged = Json.parseToJsonElement(StateFiles.merge(listOf(base, low))!!).jsonObject
    assertEquals("base + low", merged["name"]!!.jsonPrimitive.content)
    assertEquals(StateFiles.SCHEMA, merged["schema"]!!.jsonPrimitive.content)
    val battery = merged["battery"]!!.jsonArray
    assertEquals(listOf("80", "9"), battery.map { it.jsonObject["level"]!!.jsonPrimitive.content })
    assertEquals(1, merged["pay"]!!.jsonArray.size)
  }

  @Test
  fun aScalarSectionNamesTheFile() {
    val bad = file(".json", """{"battery":12}""")
    val e = assertFailsWith<IllegalArgumentException> { StateFiles.merge(listOf(bad)) }
    assertTrue("battery" in e.message.orEmpty(), e.message)
  }
}
