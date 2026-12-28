package ee.schimke.composeai.simulator.controls

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.protocol.RcCustomLayout
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcInput
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

val ControlPanelDocumentTest by testSuite {
  testFixture { ControlPanelDocumentFixture() } asContextForEach
    {
      test("every control becomes an input or an action") {
        val controls = ControlPanelDocument.controls(whs)
        assertEquals(
          listOf("heartRate", "steps", "distanceMeters", "mode", "paused", "note", "reset"),
          controls.map { it.key },
        )
        val configs = controls.map {
          (it as? ControlPanelDocument.Control.Input)?.input?.kind?.config ?: "action"
        }
        assertEquals(
          listOf(
            RcInput.RANGE, // 190 steps
            RcInput.NUMBER, // 100,000 steps: too many for a slider
            RcInput.RANGE, // 10,000 steps
            RcInput.CHOICE,
            RcInput.TOGGLE,
            RcInput.TEXT,
            "action",
          ),
          configs,
        )
        val heart = (controls[0] as ControlPanelDocument.Control.Input).input
        assertEquals("Heart rate (bpm)", heart.label)
        assertEquals("72", heart.value)
      }

      test("captures one custom input per control bound to its named value") {
        val doc = RcDocumentCodec.decode(ControlPanelDocument.capture(whs))
        val inputs = doc.operations.filterIsInstance<RcCustomLayout>()
        assertEquals(6, inputs.size)
        val keys = inputs.map { input -> input.properties.single { it.type == RcInput.KEY } }
        assertEquals(6, keys.size)
        inputs.forEach { input ->
          val value = input.properties.single { it.type == RcInput.VALUE }
          val returned = input.properties.single { it.type == RcInput.VALUE_RETURN }
          // The input writes back to the very string the host sets: one named value per control.
          assertEquals(value.intValue, returned.intValue)
        }
      }

      test("captures are reproducible") {
        assertTrue(
          ControlPanelDocument.capture(whs).contentEquals(ControlPanelDocument.capture(whs)),
        )
      }

      test("values become input strings") {
        val controls = ControlPanelDocument.controls(whs).associateBy { it.key }
        fun value(key: String, v: Any?) =
          ControlPanelDocument.inputValue(
            controls.getValue(key),
            when (v) {
              is Number -> JsonPrimitive(v)
              is Boolean -> JsonPrimitive(v)
              is String -> JsonPrimitive(v)
              else -> null
            },
          )
        assertEquals("131", value("heartRate", 131.0))
        assertEquals("3160", value("distanceMeters", 3161.0))
        assertEquals("true", value("paused", true))
        assertEquals("walk", value("mode", "walk"))
        assertNull(value("mode", "swim"))
        assertNull(value("heartRate", 999))
        assertNull(value("reset", true))
      }

      test("edits become typed values only once valid") {
        val controls = ControlPanelDocument.controls(whs).associateBy { it.key }
        fun typed(key: String, raw: String) =
          ControlPanelDocument.typedValue(
            controls.getValue(key) as ControlPanelDocument.Control.Input,
            raw,
          )
        assertEquals(JsonPrimitive(131.0), typed("heartRate", "131"))
        assertNull(typed("heartRate", "13.5"), "off the step grid")
        assertNull(typed("steps", "-"), "a half-typed number is not sent")
        assertNull(typed("steps", ""))
        assertEquals(JsonPrimitive(true), typed("paused", "true"))
        assertEquals(JsonPrimitive("walk"), typed("mode", "walk"))
        assertNull(typed("mode", "swim"))
      }

      test("a number off its step grid starts snapped rather than dropped") {
        val panel =
          Json.parseToJsonElement(
              """{"id":"location","controls":[
            {"key":"lat","label":"Latitude","type":"number","min":-90,"max":90,"step":1.0E-4}],
            "values":{"lat":51.50001}}""",
            )
            .jsonObject
        val lat =
          ControlPanelDocument.controls(panel).single() as ControlPanelDocument.Control.Input
        assertEquals("51.5", lat.input.value)
      }

      test("a text edit past its limit is not sent") {
        val note =
          ControlPanelDocument.controls(whs).single { it.key == "note" }
            as ControlPanelDocument.Control.Input
        assertEquals(20, note.maxLength)
        assertEquals(JsonPrimitive("short"), ControlPanelDocument.typedValue(note, "short"))
        assertNull(ControlPanelDocument.typedValue(note, "x".repeat(21)))
      }

      test("location is bounded number entry") {
        val panel =
          Json.parseToJsonElement(
              """{"id":"location","title":"Location","controls":[
            {"key":"lat","label":"Latitude","type":"number","min":-90,"max":90,"step":1.0E-4,"unit":"°"}],
            "values":{"lat":51.5}}""",
            )
            .jsonObject
        val lat =
          (ControlPanelDocument.controls(panel).single() as ControlPanelDocument.Control.Input)
        assertEquals(RcInput.NUMBER, lat.input.kind.config)
        assertEquals("51.5", ControlPanelDocument.inputValue(lat, JsonPrimitive(51.5)))
        assertTrue(ControlPanelDocument.capture(panel).isNotEmpty())
      }

      test("status is a label over its named text") {
        val panel =
          Json.parseToJsonElement(
              """{"id":"whs","controls":[
            {"key":"exerciseState","label":"Exercise","type":"status"},
            {"key":"lap","label":"Lap","type":"action"}],
            "values":{"exerciseState":"Active — running"}}""",
            )
            .jsonObject
        val controls = ControlPanelDocument.controls(panel)
        val status = controls.first() as ControlPanelDocument.Control.Status
        assertEquals("Exercise", status.label)
        assertEquals(
          "Active — running",
          ControlPanelDocument.inputValue(status, JsonPrimitive("Active — running")),
        )
        val doc = RcDocumentCodec.decode(ControlPanelDocument.capture(panel))
        // No input for a status line: it is text the host sets, not a control anyone edits.
        assertTrue(doc.operations.filterIsInstance<RcCustomLayout>().isEmpty())
      }
    }
}

private class ControlPanelDocumentFixture {
  /** As the simulator's `controls` command describes the built-in Health Services panel. */
  val whs =
    Json.parseToJsonElement(
        """
        {"id":"whs","title":"Health Services","order":20,"active":true,
         "controls":[
          {"key":"heartRate","label":"Heart rate","type":"integer","min":30,"max":220,"step":1,"unit":"bpm"},
          {"key":"steps","label":"Steps today","type":"integer","min":0,"max":100000,"step":1},
          {"key":"distanceMeters","label":"Distance today","type":"number","min":0,"max":100000,"step":10,"unit":"m"},
          {"key":"mode","label":"Mode","type":"choice","options":["walk","run"]},
          {"key":"paused","label":"Paused","type":"toggle"},
          {"key":"note","label":"Note","type":"text","maxLength":20},
          {"key":"reset","label":"Reset","type":"action"},
          {"key":"odd","label":"Odd","type":"hologram"}
         ],
         "values":{"heartRate":72,"steps":4200,"distanceMeters":3150,"mode":"run","paused":false}}
        """,
      )
      .jsonObject

  val JsonObject.unused: Unit
    get() = Unit
}
