package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.protocol.RcCustomLayout
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val SimulatorControlDocumentsTest by testSuite {
  testFixture { SimulatorControlDocumentsFixture() } asContextForEach
    {
      test("a viewer may ask for a panels document") {
        assertTrue(SimulatorControlDocuments.isDocumentRequest(request("whs")))
      }

      test("completes a null document with one written from the panels controls") {
        val listed = mutableListOf<JsonObject>()
        val reply =
          SimulatorControlDocuments.complete(
            request("whs"),
            Json.parseToJsonElement("""{"panel":"whs","document":null}"""),
          ) {
            listed += it.command
            panels
          } as JsonObject
        assertEquals("controls", listed.single()["cmd"]!!.jsonPrimitive.content)
        val bytes = Base64.getDecoder().decode(reply["document"]!!.jsonPrimitive.content)
        val doc = RcDocumentCodec.decode(bytes)
        // The default draws every control natively (no free text here): no custom inputs.
        assertTrue(doc.operations.isNotEmpty())
        assertEquals(0, doc.operations.filterIsInstance<RcCustomLayout>().size)
        // For the page's browser check (`controls.document.out`), the document it would be sent.
        System.getProperty("controls.document.out")?.let { File(it).writeBytes(bytes) }
      }

      test("keeps a plugins own document") {
        val own = Json.parseToJsonElement("""{"panel":"whs","document":"AQID"}""")
        assertSame(
          own,
          SimulatorControlDocuments.complete(request("whs"), own) { error("not listed") },
        )
      }

      test("an unknown panel is left as the simulator answered") {
        val reply = Json.parseToJsonElement("""{"panel":"nope","document":null}""")
        assertSame(reply, SimulatorControlDocuments.complete(request("nope"), reply) { panels })
      }

      test("captures are shared by panels with the same controls") {
        val panel =
          panels["panels"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0] as JsonObject }
        val other = JsonObject(panel + ("values" to JsonObject(mapOf("steps" to JsonPrimitive(1)))))
        assertSame(
          SimulatorControlDocuments.document(panel),
          SimulatorControlDocuments.document(other),
        )
      }

      test("a shared document carries no sessions values") {
        val spec =
          Json.parseToJsonElement(
              """{"id":"note","title":"Note","controls":[
            {"key":"note","label":"Note","type":"text","maxLength":40},
            {"key":"lat","label":"Latitude","type":"number","min":-90,"max":90,"step":1.0E-4}]}""",
            )
            .jsonObject
        fun session(note: String, lat: Double) =
          JsonObject(
            spec +
              ("values" to
                JsonObject(mapOf("note" to JsonPrimitive(note), "lat" to JsonPrimitive(lat)))),
          )
        val first = SimulatorControlDocuments.document(session("first-session-secret", 51.4934))
        val bytes = Base64.getDecoder().decode(first)
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(
          "first-session-secret" !in text,
          "a session's text is not in the shared document",
        )
        assertTrue("51.4934" !in text, "a session's location is not in the shared document")
        // The next session gets the same, value-free, document.
        assertSame(first, SimulatorControlDocuments.document(session("second", 10.0)))
      }
    }
}

private class SimulatorControlDocumentsFixture {
  val panels =
    Json.parseToJsonElement(
        """
        {"panels":[{"id":"whs","title":"Health Services","active":true,"document":false,
          "controls":[
            {"key":"heartRate","label":"Heart rate","type":"integer","min":30,"max":220,"step":1,"unit":"bpm"},
            {"key":"steps","label":"Steps today","type":"integer","min":0,"max":100000,"step":1},
            {"key":"paused","label":"Paused","type":"toggle"},
            {"key":"reset","label":"Reset","type":"action"}],
          "values":{"heartRate":72,"steps":4200,"paused":false}}]}
        """,
      )
      .jsonObject

  fun request(panel: String) =
    assertIs<SimulatorControlPolicy.Decision.Allowed>(
      SimulatorControlPolicy.check(
        Json.parseToJsonElement("""{"cmd":"controls","op":"document","panel":"$panel"}""")
          .jsonObject,
        listOf(SimulatorDevice.WATCH),
        SimulatorControlPolicy.Tier.VIEWER,
      ),
    )
}
