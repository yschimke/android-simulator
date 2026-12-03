package ee.schimke.composeai.simulator.controls.panels

import androidx.compose.runtime.Composable
import ee.schimke.composeai.rccreation.compose.layout.RemoteArrangement
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.clip
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.shapes.RemoteRoundedCornerShape
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rf
import ee.schimke.composeai.rccreation.compose.state.rsp
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.PanelControls

/**
 * The Health Services panel as its plugin writes it, a whole document rather than a row per
 * control: the exercise first, as a card with its state, laps, time and totals side by side and its
 * buttons in one row, then the watch's daily readings. Same control keys as the built-in panel's
 * spec (`BuiltInControlPanels.HEALTH_SERVICES`), so the host and plugin are unchanged.
 */
object HealthServicesPanel {
  const val HEIGHT_DP = 552

  fun capture(): ByteArray =
    ControlPanelDocument.capture(ControlPanelDocument.WIDTH_DP, HEIGHT_DP) { Panel() }

  @Composable
  @RemoteComposable
  fun Panel() {
    RemoteColumn(modifier = RemoteModifier.fillMaxWidth().padding(8.rdp)) {
      PanelControls.Header("Health Services")
      ExerciseCard()
      PanelControls.NumberControl(
        "heartRate",
        "Heart rate",
        min = 30.0,
        max = 220.0,
        step = 1.0,
        unit = "bpm",
      )
      PanelControls.NumberControl(
        "steps",
        "Steps today",
        min = 0.0,
        max = 100_000.0,
        step = 1.0,
        coarseStep = 1_000.0,
      )
      PanelControls.NumberControl(
        "distanceMeters",
        "Distance today",
        min = 0.0,
        max = 100_000.0,
        step = 10.0,
        unit = "m",
        integer = false,
        coarseStep = 1_000.0,
      )
      PanelControls.NumberControl(
        "calories",
        "Calories today",
        min = 0.0,
        max = 10_000.0,
        step = 1.0,
        unit = "kcal",
        integer = false,
        coarseStep = 100.0,
      )
      PanelControls.NumberControl(
        "floors",
        "Floors today",
        min = 0.0,
        max = 500.0,
        step = 1.0,
        integer = false,
      )
    }
  }

  @Composable
  @RemoteComposable
  private fun ExerciseCard() {
    RemoteColumn(
      modifier =
        RemoteModifier.fillMaxWidth()
          .padding(horizontal = 8.rdp, vertical = 4.rdp)
          .clip(RemoteRoundedCornerShape(12.rdp))
          .background(PanelControls.track)
          .padding(12.rdp),
    ) {
      PanelControls.Label("Exercise")
      RemoteText(
        PanelControls.textValue("exercise"),
        color = PanelControls.text,
        fontSize = 20.rsp,
      )
      RemoteRow(
        modifier = RemoteModifier.fillMaxWidth().padding(vertical = 8.rdp),
        horizontalArrangement = RemoteArrangement.spacedBy(8.rdp),
      ) {
        Stat("laps", "Laps", RemoteModifier.weight(0.6f.rf))
        Stat("activeTime", "Time", RemoteModifier.weight(0.8f.rf))
        Stat("exerciseTotals", "Totals", RemoteModifier.weight(1.6f.rf))
      }
      PanelControls.ActionRow(RemoteModifier.fillMaxWidth(), inset = false) {
        // None filled: which applies depends on the exercise's state, which the card shows.
        PanelControls.ActionButton("lap", "Lap", primary = false)
        PanelControls.ActionButton("pause", "Pause", primary = false)
        PanelControls.ActionButton("resume", "Resume", primary = false)
        PanelControls.ActionButton("end", "End", primary = false)
      }
    }
  }

  @Composable
  @RemoteComposable
  private fun Stat(key: String, label: String, modifier: RemoteModifier) {
    RemoteColumn(modifier = modifier) {
      PanelControls.Label(label)
      RemoteText(PanelControls.textValue(key), color = PanelControls.text, fontSize = 14.rsp)
    }
  }
}
