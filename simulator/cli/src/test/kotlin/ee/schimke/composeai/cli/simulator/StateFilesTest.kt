package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val StateFilesTest by testSuite {
  test("no files is no state") {
    assertNull(StateFiles.merge(emptyList()))
  }

  test("yaml and json layer with the last file last") {
    val base = file(".yaml", "name: base\nauth:\n  email: a@example.com\nbattery:\n  level: 80\n")
    val low = file(".json", """{"name":"low","battery":{"level":9},"pay":{"readyToPay":false}}""")
    val merged = Json.parseToJsonElement(StateFiles.merge(listOf(base, low))!!).jsonObject
    assertEquals("base + low", merged["name"]!!.jsonPrimitive.content)
    assertEquals(StateFiles.SCHEMA, merged["schema"]!!.jsonPrimitive.content)
    val battery = merged["battery"]!!.jsonArray
    assertEquals(listOf("80", "9"), battery.map { it.jsonObject["level"]!!.jsonPrimitive.content })
    assertEquals(1, merged["pay"]!!.jsonArray.size)
  }

  test("a scalar section names the file") {
    val bad = file(".json", """{"battery":12}""")
    val e = assertFailsWith<IllegalArgumentException> { StateFiles.merge(listOf(bad)) }
    assertTrue("battery" in e.message.orEmpty(), e.message)
  }

  test("include merges first and relative to the including file") {
    val dir = kotlin.io.path.createTempDirectory("state").toFile().apply { deleteOnExit() }
    File(dir, "shared").mkdirs()
    File(dir, "shared/base.yaml").writeText("name: base\nbattery:\n  level: 80\n")
    val top =
      File(dir, "top.json").apply {
        writeText("""{"include":"shared/base.yaml","name":"top","battery":{"level":9}}""")
      }
    val merged = Json.parseToJsonElement(StateFiles.merge(listOf(top))!!).jsonObject
    assertEquals("base + top", merged["name"]!!.jsonPrimitive.content)
    assertEquals(
      listOf("80", "9"),
      merged["battery"]!!.jsonArray.map { it.jsonObject["level"]!!.jsonPrimitive.content },
    )
    assertNull(merged["include"])
  }

  test("an include cycle is an error") {
    val dir = kotlin.io.path.createTempDirectory("state").toFile().apply { deleteOnExit() }
    File(dir, "a.json").writeText("""{"include":"b.json"}""")
    File(dir, "b.json").writeText("""{"include":["a.json"]}""")
    val e =
      assertFailsWith<IllegalArgumentException> { StateFiles.merge(listOf(File(dir, "a.json"))) }
    assertTrue("cycle" in e.message.orEmpty(), e.message)
  }

  test("devices apply after the shared sections for that device only") {
    val state =
      file(
        ".yaml",
        "battery:\n  level: 50\ndevices:\n  watch:\n    battery:\n      level: 20\n" +
          "    auth:\n      signedIn: false\n",
      )
    val merged = StateFiles.merge(listOf(state))
    val watch = Json.parseToJsonElement(StateFiles.forDevice(merged, "watch")!!).jsonObject
    assertEquals(
      listOf("50", "20"),
      watch["battery"]!!.jsonArray.map { it.jsonObject["level"]!!.jsonPrimitive.content },
    )
    assertEquals(1, watch["auth"]!!.jsonArray.size)
    assertNull(watch["devices"])
    val phone = Json.parseToJsonElement(StateFiles.forDevice(merged, "phone")!!).jsonObject
    assertEquals(1, phone["battery"]!!.jsonArray.size)
    assertNull(phone["auth"])
    assertNull(phone["devices"])
    assertNull(StateFiles.forDevice(null, "phone"))
  }
}

private fun file(name: String, text: String): File =
  File.createTempFile("state", name).apply {
    writeText(text)
    deleteOnExit()
  }
