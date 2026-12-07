@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.simulator.controls.panels

import androidx.compose.runtime.Composable
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.compose.action.hostAction
import ee.schimke.composeai.rccreation.compose.layout.RemoteAlignment
import ee.schimke.composeai.rccreation.compose.layout.RemoteArrangement
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.RemoteRole
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.border
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.modifier.clip
import ee.schimke.composeai.rccreation.compose.modifier.size
import ee.schimke.composeai.rccreation.compose.modifier.width
import ee.schimke.composeai.rccreation.compose.shapes.RemoteCircleShape
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rccreation.compose.state.rsp
import ee.schimke.composeai.rccreation.compose.text.RemoteFontWeight
import ee.schimke.composeai.simulator.controls.PanelControls

/**
 * The parts of a physical remote, for panels that look like the controller they stand for (the TV
 * remote, the car's rotary controller): a round D-pad with its select button in the middle, and
 * round buttons labelled underneath. Each button fires its control's action, as
 * [PanelControls.ActionButton] does.
 */
object RemoteButtons {
  /** The D-pad's diameter. */
  const val PAD_DP = 184

  /** A round button with its label under it: the button and the label's line. */
  const val ROUND_DP = 52 + 20

  private const val ARROW_DP = 56
  private const val CENTER_DP = 72

  /** The keys of a D-pad's five buttons. */
  data class Pad(
    val up: String,
    val left: String,
    val center: String,
    val right: String,
    val down: String,
  )

  /**
   * A round pad with an arrow at each edge and [centerLabel] filled in the middle, as on a TV
   * remote or the top of a rotary controller.
   */
  @Composable
  @RemoteComposable
  fun DPad(keys: Pad, centerLabel: String) {
    RemoteBox(
      modifier =
        RemoteModifier.size(PAD_DP.rdp).clip(RemoteCircleShape).background(PanelControls.track),
      contentAlignment = RemoteAlignment.Center,
    ) {
      RemoteColumn(horizontalAlignment = RemoteAlignment.CenterHorizontally) {
        Arrow(keys.up, "▲")
        RemoteRow(verticalAlignment = RemoteAlignment.CenterVertically) {
          Arrow(keys.left, "◀")
          RemoteBox(
            modifier =
              RemoteModifier.size(CENTER_DP.rdp)
                .clip(RemoteCircleShape)
                .background(PanelControls.accent)
                .clickable(hostAction(keys.center.rs), role = RemoteRole.Button),
            contentAlignment = RemoteAlignment.Center,
          ) {
            RemoteText(
              centerLabel.rs,
              color = PanelControls.onAccent,
              fontSize = 15.rsp,
              fontWeight = RemoteFontWeight(600),
            )
          }
          Arrow(keys.right, "▶")
        }
        Arrow(keys.down, "▼")
      }
    }
  }

  @Composable
  @RemoteComposable
  private fun Arrow(key: String, glyph: String) {
    RemoteBox(
      modifier =
        RemoteModifier.size(ARROW_DP.rdp)
          .clip(RemoteCircleShape)
          .clickable(hostAction(key.rs), role = RemoteRole.Button),
      contentAlignment = RemoteAlignment.Center,
    ) {
      RemoteText(glyph.rs, color = PanelControls.text, fontSize = 20.rsp)
    }
  }

  /**
   * A round, outlined button showing [glyph], with [label] under it; [narrow] to sit either side of
   * a [DPad].
   */
  @Composable
  @RemoteComposable
  fun RoundButton(key: String, glyph: String, label: String, narrow: Boolean = false) {
    RemoteColumn(
      modifier = RemoteModifier.width((if (narrow) 72 else 84).rdp),
      verticalArrangement = RemoteArrangement.spacedBy(4.rdp),
      horizontalAlignment = RemoteAlignment.CenterHorizontally,
    ) {
      RemoteBox(
        modifier =
          RemoteModifier.size(48.rdp)
            .clip(RemoteCircleShape)
            .border(1.rdp, PanelControls.accent, RemoteCircleShape)
            .clickable(hostAction(key.rs), role = RemoteRole.Button),
        contentAlignment = RemoteAlignment.Center,
      ) {
        RemoteText(glyph.rs, color = PanelControls.accent, fontSize = 20.rsp)
      }
      PanelControls.Label(label)
    }
  }
}
