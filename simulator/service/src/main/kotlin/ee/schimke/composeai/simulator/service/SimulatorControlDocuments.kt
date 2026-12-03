package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument
import java.util.Base64
import java.util.Collections
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The Remote Compose document of a control panel, for the page's player: `controls` `document`
 * answers with a plugin's own document when it has one (`ControlPanel.document()`), and otherwise
 * with `null`, which this completes with the default [NativeControlPanelDocument] writes from the
 * panel's controls, as the simulator lists them.
 *
 * A document depends on a panel's controls alone, never its values, so captures are kept by those
 * (a few hundred bytes of JSON) and shared across sessions: one per kind of panel, not per viewer.
 */
internal object SimulatorControlDocuments {
  private const val MAX_CACHED = 64

  private val captured: MutableMap<String, String> =
    Collections.synchronizedMap(
      object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) =
          size > MAX_CACHED
      },
    )

  fun isDocumentRequest(decision: SimulatorControlPolicy.Decision.Allowed): Boolean =
    decision.cmd == "controls" &&
      (decision.command["op"] as? JsonPrimitive)?.contentOrNull == "document"

  /**
   * [result], the simulator's answer to [decision] (`{"panel", "document": base64 | null}`), with a
   * generated document in place of a null one. [list] runs `controls` on the same device.
   */
  fun complete(
    decision: SimulatorControlPolicy.Decision.Allowed,
    result: JsonElement?,
    list: (SimulatorControlPolicy.Decision.Allowed) -> JsonElement?,
  ): JsonElement? {
    val reply = result as? JsonObject ?: return result
    if ((reply["document"] as? JsonPrimitive)?.isString == true) return result
    val id = (decision.command["panel"] as? JsonPrimitive)?.contentOrNull ?: return result
    val listed =
      list(
        SimulatorControlPolicy.Decision.Allowed(
          "controls",
          decision.device,
          JsonObject(mapOf("cmd" to JsonPrimitive("controls"))),
        ),
      )
        as? JsonObject
    val panel =
      (listed?.get("panels") as? JsonArray)?.firstOrNull {
        ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull == id
      } as? JsonObject ?: return result
    return JsonObject(reply + ("document" to JsonPrimitive(document(panel))))
  }

  /**
   * [panel]'s generated document, base64. Captured from its controls alone, never its values: the
   * document is shared by every session whose panel has the same controls, so a value of one
   * session's (a location, a text) must not be written into it. The page sets this session's values
   * as its named values.
   */
  fun document(panel: JsonObject): String {
    val key = panel["id"].toString() + panel["controls"].toString()
    captured[key]?.let {
      return it
    }
    val made =
      Base64.getEncoder()
        .encodeToString(NativeControlPanelDocument.capture(JsonObject(panel - "values")))
    captured[key] = made
    return made
  }
}
