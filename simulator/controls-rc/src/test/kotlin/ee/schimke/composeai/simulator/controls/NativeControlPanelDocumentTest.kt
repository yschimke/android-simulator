package ee.schimke.composeai.simulator.controls

import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument.Control
import ee.schimke.composeai.simulator.controls.panels.HealthServicesPanel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class NativeControlPanelDocumentTest {
  private val panel =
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

  private val controls = NativeControlPanelDocument.controls(panel)

  @Test
  fun namedValuesAreTyped() {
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

  @Test
  fun editsAreCheckedAgainstTheSpec() {
    fun edit(name: String, value: Any?) = NativeControlPanelDocument.editOf(controls, name, value)
    assertEquals(JsonPrimitive(3.0), edit("n", 3.2f))
    assertEquals(JsonPrimitive(10.0), edit("n", 99f))
    assertEquals(JsonPrimitive(8), edit("i", 8f))
    assertEquals(JsonPrimitive(true), edit("t", 1))
    assertEquals(JsonPrimitive(false), edit("t", 0))
    assertEquals(JsonPrimitive("a"), edit("c", "a"))
    assertNull(edit("c", "z"))
    assertEquals(JsonPrimitive("abc"), edit("x", "abc"))
    assertNull(edit("x", "abcd"))
    assertEquals(JsonPrimitive(true), edit("go", null))
    assertNull(edit("s", "anything"))
    assertNull(edit("unknown", 1))
  }

  @Test
  fun consecutiveActionsShareARow() {
    val groups = NativeControlPanelDocument.groups(controls)
    assertEquals(listOf("go", "stop"), groups.last().map { it.key })
    assertEquals(controls.size - 1, groups.size)
  }

  @Test
  fun longRangesGetACoarseStep() {
    val i = controls[1] as Control.Number
    assertEquals(5000.0, NativeControlPanelDocument.coarseStep(i))
    assertNull(NativeControlPanelDocument.coarseStep(controls[0] as Control.Number))
  }

  @Test
  fun capturesDocuments() {
    assertTrue(NativeControlPanelDocument.capture(panel).isNotEmpty())
    assertTrue(HealthServicesPanel.capture().isNotEmpty())
  }
}
