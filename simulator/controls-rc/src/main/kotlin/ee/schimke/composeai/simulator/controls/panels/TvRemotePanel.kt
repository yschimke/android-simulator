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
 * The TV remote panel laid out like a remote: the round D-pad with OK in the middle, then Back,
 * Home and play/pause, then the last key pressed. Same control keys as the built-in panel's spec
 * (`BuiltInControlPanels.TV_REMOTE`), so the host and the simulator are unchanged.
 */
object TvRemotePanel {
  const val HEIGHT_DP =
    16 +
      PanelControls.HEADER_DP +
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
      PanelControls.Header("TV remote")
      RemoteColumn(modifier = RemoteModifier.padding(vertical = 8.rdp)) {
        RemoteButtons.DPad(
          RemoteButtons.Pad(
            up = "DPAD_UP",
            left = "DPAD_LEFT",
            center = "DPAD_CENTER",
            right = "DPAD_RIGHT",
            down = "DPAD_DOWN",
          ),
          centerLabel = "OK",
        )
      }
      RemoteRow(
        modifier = RemoteModifier.padding(vertical = 8.rdp),
        horizontalArrangement = RemoteArrangement.spacedBy(16.rdp),
      ) {
        RemoteButtons.RoundButton("BACK", "←", "Back")
        RemoteButtons.RoundButton("HOME", "⌂", "Home")
        RemoteButtons.RoundButton("MEDIA_PLAY_PAUSE", "▶‖", "Play / pause")
      }
      PanelControls.StatusLine("lastKey", "Last key")
    }
  }
}
