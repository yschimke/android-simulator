package ee.schimke.composeai.simulator.controls.previews

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.simulator.BuiltInControlPanels
import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument
import ee.schimke.composeai.simulator.controls.panels.HealthServicesPanel
import ee.schimke.composeai.simulator.controls.player.NativePanelPlayer
import ee.schimke.composeai.simulator.controls.player.setNativeValues
import ee.schimke.composeai.simulator.play.core.PlayCoreControlsSpec
import kotlinx.serialization.json.JsonObject

// PROTOTYPE: panels that are whole Remote Compose documents, drawn by the document itself. The
// first is the Health Services panel as its plugin would write it; the others are the default a
// plugin gets from its spec alone.

private val WHS_VALUES =
  mapOf(
    "heartRate" to 132,
    "steps" to 8_420,
    "distanceMeters" to 6_100,
    "calories" to 410,
    "floors" to 6,
    "exercise" to "Active · Running",
    "laps" to "3",
    "activeTime" to "18:42",
    "exerciseTotals" to "3.20 km · 4100 steps",
  )

/** Plays [document] for [panel], as the desktop's Controls window would. */
@Composable
private fun PlayedNative(panel: JsonObject, document: (JsonObject) -> ByteArray) {
  val bytes = remember(panel) { document(panel) }
  val controls = remember(panel) { NativeControlPanelDocument.controls(panel) }
  val named =
    remember(panel) {
      mutableStateMapOf<String, RcNamedValue>().also { setNativeValues(it, controls, panel) }
    }
  NativePanelPlayer(bytes, controls, named, onSet = { _, _ -> }, Modifier.fillMaxSize())
}

@Preview(
  name = "Health Services, the plugin's own",
  widthDp = 360,
  heightDp = HealthServicesPanel.HEIGHT_DP,
  showBackground = true,
)
@Composable
fun HealthServicesOwnPanelPreview() {
  PlayedNative(builtIn(BuiltInControlPanels.HEALTH_SERVICES, WHS_VALUES)) {
    HealthServicesPanel.capture()
  }
}

@Preview(name = "Health Services, default", widthDp = 360, heightDp = 752, showBackground = true)
@Composable
fun HealthServicesDefaultNativePanelPreview() {
  PlayedNative(builtIn(BuiltInControlPanels.HEALTH_SERVICES, WHS_VALUES)) {
    NativeControlPanelDocument.capture(it)
  }
}

@Preview(name = "Play updates, default", widthDp = 360, heightDp = 880, showBackground = true)
@Composable
fun PlayUpdatesDefaultNativePanelPreview() {
  PlayedNative(
    builtIn(
      PlayCoreControlsSpec.SPEC,
      mapOf(
        "updateAvailable" to true,
        "availableVersionCode" to 42,
        "stalenessDays" to 3,
        "priority" to 4,
        "allowFlexible" to true,
        "allowImmediate" to false,
        "installStatus" to "downloading",
        "updateFlowOutcome" to "ok",
        "download" to "12 MB / 30 MB (40%)",
        "reviewOutcome" to "ok",
        "reviews" to "1",
      ),
    ),
  ) {
    NativeControlPanelDocument.capture(it)
  }
}
