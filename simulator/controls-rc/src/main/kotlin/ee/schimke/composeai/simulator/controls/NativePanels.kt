package ee.schimke.composeai.simulator.controls

import ee.schimke.composeai.simulator.controls.panels.HealthServicesPanel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * PROTOTYPE: the document a host plays for a panel that has none from its plugin
 * (`ControlPanel.document()`): a built-in panel's own, written in Remote Compose like a plugin's
 * would be, or else the default [NativeControlPanelDocument] writes from the panel's controls.
 */
object NativePanels {
  private class Own(val heightDp: Int, val capture: () -> ByteArray)

  /** Built-in panels with a document of their own, by panel id. */
  private val own: Map<String, Own> =
    mapOf("whs" to Own(HealthServicesPanel.HEIGHT_DP, HealthServicesPanel::capture))

  /** [panel]'s document: its own, or the default from its controls. */
  fun document(panel: JsonObject): ByteArray =
    own[panel.id()]?.capture?.invoke() ?: NativeControlPanelDocument.capture(panel)

  /** [document]'s height in dp, for a host that lays the player out before it plays. */
  fun heightDp(panel: JsonObject): Int =
    own[panel.id()]?.heightDp
      ?: NativeControlPanelDocument.heightDp(NativeControlPanelDocument.controls(panel))

  private fun JsonObject.id(): String? = (this["id"] as? JsonPrimitive)?.contentOrNull
}
