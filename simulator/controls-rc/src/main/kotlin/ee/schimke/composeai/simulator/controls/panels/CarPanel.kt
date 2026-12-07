@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.simulator.controls.panels

import androidx.compose.runtime.Composable
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.compose.layout.RemoteAlignment
import ee.schimke.composeai.rccreation.compose.layout.RemoteArrangement
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.PanelControls

/**
 * The Car panel laid out like the car's rotary controller: the Touchscreen toggle and what input
 * the car takes, then the controller seen from above (the knob pushed to select and nudged four
 * ways, with a turn either side of it) and its Back button, then the last key it sent. Same control
 * keys as the plugin's spec (`CarControlsSpec`), so the host and plugin are unchanged.
 */
object CarPanel {
  const val HEIGHT_DP =
    16 +
      PanelControls.HEADER_DP +
      PanelControls.TOGGLE_DP +
      PanelControls.STATUS_DP +
      RemoteButtons.PAD_DP +
      16 +
      RemoteButtons.ROUND_DP +
      16 +
      PanelControls.STATUS_DP

  fun capture(): ByteArray =
    ControlPanelDocument.capture(ControlPanelDocument.WIDTH_DP, HEIGHT_DP) { Panel() }

  @Composable
  @RemoteComposable
  fun Panel() {
    RemoteColumn(
      modifier = RemoteModifier.fillMaxWidth().padding(8.rdp),
      horizontalAlignment = RemoteAlignment.CenterHorizontally,
    ) {
      PanelControls.Header("Car")
      PanelControls.ToggleControl("touchscreen", "Touchscreen")
      PanelControls.StatusLine("input", "Input")
      RemoteRow(
        modifier = RemoteModifier.padding(vertical = 8.rdp),
        horizontalArrangement = RemoteArrangement.spacedBy(4.rdp),
        verticalAlignment = RemoteAlignment.CenterVertically,
      ) {
        RemoteButtons.RoundButton("rotateLeft", "↺", "Turn left", narrow = true)
        RemoteButtons.DPad(
          RemoteButtons.Pad(
            up = "nudgeUp",
            left = "nudgeLeft",
            center = "select",
            right = "nudgeRight",
            down = "nudgeDown",
          ),
          centerLabel = "Push",
        )
        RemoteButtons.RoundButton("rotateRight", "↻", "Turn right", narrow = true)
      }
      RemoteRow(modifier = RemoteModifier.padding(vertical = 8.rdp)) {
        RemoteButtons.RoundButton("back", "←", "Back")
      }
      PanelControls.StatusLine("lastKey", "Last key")
    }
  }
}
