package ee.schimke.composeai.simulator.controls

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument.Control
import ee.schimke.composeai.simulator.controls.panels.HealthServicesPanel
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

val NativeControlPanelDocumentTest by testSuite {
  testFixture { NativeControlPanelDocumentFixture() } asContextForEach
    {
      test("named values are typed") {
        assertEquals(
          mapOf(
            NativeControlPanelDocument.TITLE to "Panel",
            NativeControlPanelDocument.ACTIVE to false,
            "n" to 2.5f,
            "i" to 7f,
            "t" to true,
            "c" to "b",
            "c#index" to 1,
            "s" to "ok",
            "x" to "",
          ),
          NativeControlPanelDocument.namedValues(controls, panel),
        )
      }

      test("a cleared choice chooses nothing") {
        val cleared = JsonObject(panel + ("values" to Json.parseToJsonElement("""{"c":null}""")))
        val named = NativeControlPanelDocument.namedValues(controls, cleared)
        assertEquals("", named["c"])
        assertEquals(-1, named["c#index"])
      }

      test("edits are checked against the spec") {
        fun edit(name: String, value: Any?) =
          NativeControlPanelDocument.editOf(controls, name, value)
        assertEquals(JsonPrimitive(3.0), edit("n", 3.2f))
        assertEquals(JsonPrimitive(10.0), edit("n", 99f))
        assertEquals(JsonPrimitive(8), edit("i", 8f))
        assertEquals(JsonPrimitive(true), edit("t", 1))
        assertEquals(JsonPrimitive(false), edit("t", 0))
        // A plugin document's rc:input/toggle reports text.
        assertEquals(JsonPrimitive(true), edit("t", "true"))
        assertEquals(JsonPrimitive(false), edit("t", "false"))
        assertNull(edit("t", "maybe"))
        // Typed numbers must be finite: NaN and Infinity are not values.
        assertEquals(JsonPrimitive(2.5), edit("n", "2.5"))
        assertNull(edit("n", "NaN"))
        assertNull(edit("n", "Infinity"))
        assertNull(edit("n", Float.NaN))
        assertEquals(JsonPrimitive("a"), edit("c", "a"))
        assertNull(edit("c", "z"))
        assertEquals(JsonPrimitive("abc"), edit("x", "abc"))
        assertNull(edit("x", "abcd"))
        assertEquals(JsonPrimitive(true), edit("go", null))
        assertNull(edit("s", "anything"))
        assertNull(edit("unknown", 1))
      }

      test("consecutive actions share a row") {
        val groups = NativeControlPanelDocument.groups(controls)
        assertEquals(listOf("go", "stop"), groups.last().map { it.key })
        assertEquals(controls.size - 1, groups.size)
      }

      test("long ranges get a coarse step") {
        val i = controls[1] as Control.Number
        assertEquals(5000.0, NativeControlPanelDocument.coarseStep(i))
        assertNull(NativeControlPanelDocument.coarseStep(controls[0] as Control.Number))
      }

      test("captures documents and reads their height") {
        val default = NativeControlPanelDocument.capture(panel)
        assertEquals(
          NativeControlPanelDocument.heightDp(controls),
          NativeControlPanelDocument.heightDp(default),
        )
        assertEquals(
          HealthServicesPanel.HEIGHT_DP,
          NativeControlPanelDocument.heightDp(HealthServicesPanel.capture()),
        )
        assertNull(NativeControlPanelDocument.heightDp(byteArrayOf(1, 2, 3)))
      }

      test("writes each panels document as a resource") {
        val out = kotlin.io.path.createTempDirectory("panels").toFile()
        PanelDocuments.write(out)
        val whs = java.io.File(out, "simulator-panels/whs.rc")
        assertTrue(whs.isFile)
        assertEquals(
          HealthServicesPanel.HEIGHT_DP,
          NativeControlPanelDocument.heightDp(whs.readBytes()),
        )
      }

      test("wide integers are exact text") {
        val wide =
          Json.parseToJsonElement(
              """{"id":"v","controls":[
            {"key":"v","label":"Version","type":"integer","min":0,"max":2100000000,"step":1}],
            "values":{"v":100000001}}""",
            )
            .jsonObject
        val controls = NativeControlPanelDocument.controls(wide)
        assertTrue((controls.single() as Control.Number).exact)
        assertEquals("100000001", NativeControlPanelDocument.namedValues(controls, wide)["v"])
        assertEquals(
          JsonPrimitive(100000002),
          NativeControlPanelDocument.editOf(controls, "v", "100000002"),
        )
      }

      test("a choice with many options gets the rows it wraps") {
        val formats = (1..13).map { "FORMAT_$it" }
        val panel =
          Json.parseToJsonElement(
              """{"id":"s","controls":[{"key":"f","label":"Format","type":"choice","options":${
            formats.joinToString(",", "[", "]") { "\"$it\"" }
          }}]}""",
            )
            .jsonObject
        val controls = NativeControlPanelDocument.controls(panel)
        // 13 chips of 88-96dp, three then two to a 288dp line: 5 lines, so its label and padding
        // (28dp) and 5 * 32dp, exactly: not rounded up to whole rows, which left a gap under the
        // chips.
        assertEquals(
          16 + PanelControls.HEADER_DP + 28 + 5 * 32,
          NativeControlPanelDocument.heightDp(controls),
        )
      }
    }
}

private class NativeControlPanelDocumentFixture {
  val panel =
    Json.parseToJsonElement(
        """
        {"id":"p","title":"Panel","active":false,
         "controls":[
          {"key":"n","label":"N","type":"number","min":0,"max":10,"step":0.5,"unit":"m"},
          {"key":"i","label":"I","type":"integer","min":0,"max":100000,"step":1},
          {"key":"t","label":"T","type":"toggle"},
          {"key":"c","label":"C","type":"choice","options":["a","b"]},
          {"key":"s","label":"S","type":"status"},
          {"key":"x","label":"X","type":"text","maxLength":3},
          {"key":"go","label":"Go","type":"action"},
          {"key":"stop","label":"Stop","type":"action"}
         ],
         "values":{"n":2.5,"i":7,"t":true,"c":"b","s":"ok","x":null}}
        """,
      )
      .jsonObject

  val controls = NativeControlPanelDocument.controls(panel)
}
