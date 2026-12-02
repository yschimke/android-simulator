package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.rcplayer.protocol.RcCustomLayout
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SimulatorControlDocumentsTest {
  private val panels =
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

  private fun request(panel: String) =
    assertIs<SimulatorControlPolicy.Decision.Allowed>(
      SimulatorControlPolicy.check(
        Json.parseToJsonElement("""{"cmd":"controls","op":"document","panel":"$panel"}""")
          .jsonObject,
        listOf(SimulatorDevice.WATCH),
        SimulatorControlPolicy.Tier.VIEWER,
      ),
    )

  @Test
  fun aViewerMayAskForAPanelsDocument() {
    assertTrue(SimulatorControlDocuments.isDocumentRequest(request("whs")))
  }

  @Test
  fun completesANullDocumentWithOneWrittenFromThePanelsControls() {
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
    assertEquals(3, doc.operations.filterIsInstance<RcCustomLayout>().size)
    // For the page's browser check (`controls.document.out`), the document it would be sent.
    System.getProperty("controls.document.out")?.let { File(it).writeBytes(bytes) }
  }

  @Test
  fun keepsAPluginsOwnDocument() {
    val own = Json.parseToJsonElement("""{"panel":"whs","document":"AQID"}""")
    assertSame(
      own,
      SimulatorControlDocuments.complete(request("whs"), own) { error("not listed") },
    )
  }

  @Test
  fun anUnknownPanelIsLeftAsTheSimulatorAnswered() {
    val reply = Json.parseToJsonElement("""{"panel":"nope","document":null}""")
    assertSame(reply, SimulatorControlDocuments.complete(request("nope"), reply) { panels })
  }

  @Test
  fun capturesAreSharedByPanelsWithTheSameControls() {
    val panel =
      panels["panels"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0] as JsonObject }
    val other = JsonObject(panel + ("values" to JsonObject(mapOf("steps" to JsonPrimitive(1)))))
    assertSame(SimulatorControlDocuments.document(panel), SimulatorControlDocuments.document(other))
  }
}
