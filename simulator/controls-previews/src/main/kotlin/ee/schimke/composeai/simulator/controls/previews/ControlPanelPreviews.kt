package ee.schimke.composeai.simulator.controls.previews

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.simulator.BuiltInControlPanels
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.player.ControlPanelPlayer
import ee.schimke.composeai.simulator.controls.player.setValues
import ee.schimke.composeai.simulator.plugin.ControlSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Each panel as the simulator's `controls` command describes it, with the values a session might
// report, played by the desktop Controls window's player. The `@Preview` sizes are a generated
// document's: 360dp wide, 16dp + 64dp a control tall.

/** A panel's `controls` description, as `SimulatorControls` writes it. */
internal fun panel(
  id: String,
  title: String,
  controls: List<ControlSpec>,
  values: Map<String, Any>,
): JsonObject =
  JsonObject(
    mapOf(
      "id" to JsonPrimitive(id),
      "title" to JsonPrimitive(title),
      "active" to JsonPrimitive(true),
      "document" to JsonPrimitive(false),
      "controls" to JsonArray(controls.map { Json.parseToJsonElement(it.toJson().toString()) }),
      "values" to
        JsonObject(
          values.mapValues { (_, v) ->
            when (v) {
              is Number -> JsonPrimitive(v)
              is Boolean -> JsonPrimitive(v)
              else -> JsonPrimitive(v.toString())
            }
          },
        ),
    ),
  )

internal fun builtIn(
  panel: ee.schimke.composeai.simulator.plugin.ControlPanelSpec,
  values: Map<String, Any>,
) = panel(panel.id, panel.title, panel.controls, values)

/** Plays [panel]'s generated document with its values. */
@Composable
internal fun Played(panel: JsonObject) {
  val document = remember(panel) { ControlPanelDocument.capture(panel) }
  val controls = remember(panel) { ControlPanelDocument.controls(panel).associateBy { it.key } }
  val named =
    remember(panel) {
      mutableStateMapOf<String, RcNamedValue>().also {
        setValues(it, controls, panel["values"] as? JsonObject)
      }
    }
  ControlPanelPlayer(document, controls, named, onSet = { _, _ -> })
}

/** A TV's remote, laid out like one, after the D-pad moved the focus down. */
@Preview(
  name = "TV remote",
  widthDp = 360,
  heightDp = ee.schimke.composeai.simulator.controls.panels.TvRemotePanel.HEIGHT_DP,
  showBackground = true,
)
@Composable
fun TvRemotePanelPreview() {
  PlayedNative(builtIn(BuiltInControlPanels.TV_REMOTE, mapOf("lastKey" to "▼"))) {
    ee.schimke.composeai.simulator.controls.panels.TvRemotePanel.capture()
  }
}

/** The device's location: a fix at Westminster, walking east. */
@Preview(name = "Location", widthDp = 360, heightDp = 464, showBackground = true)
@Composable
fun LocationPanelPreview() {
  Played(
    builtIn(
      BuiltInControlPanels.LOCATION,
      mapOf(
        "place" to "London",
        "lat" to 51.5007,
        "lng" to -0.1246,
        "accuracy" to 5,
        "altitude" to 20,
        "speed" to 1.4,
        "bearing" to 90,
      ),
    ),
  )
}

/** A watch's Health Services: heart rate, a morning's totals, and a run three laps in. */
@Preview(name = "Health Services", widthDp = 360, heightDp = 848, showBackground = true)
@Composable
fun HealthServicesPanelPreview() {
  Played(
    builtIn(
      BuiltInControlPanels.HEALTH_SERVICES,
      mapOf(
        "heartRate" to 72,
        "steps" to 4200,
        "distanceMeters" to 3150,
        "calories" to 180,
        "floors" to 4,
        "exercise" to "Active · Running",
        "laps" to "3",
        "activeTime" to "18:42",
        "exerciseTotals" to "3.20 km · 4100 steps · 275 kcal",
      ),
    ),
  )
}

/**
 * A plugin's own panel, as `docs/SIMULATOR.md`'s example SDK declares it: every kind of control a
 * plugin can offer — a slider, a bounded number, a choice, a toggle, text and an action.
 */
@Preview(name = "Example plugin", widthDp = 360, heightDp = 400, showBackground = true)
@Composable
fun ExamplePluginPanelPreview() {
  Played(
    panel(
      "example-sdk",
      "Example SDK",
      listOf(
        ControlSpec.integer("pending", "Pending orders", 0, 50),
        ControlSpec.integer("balance", "Balance", 0, 1_000_000).withUnit("¢"),
        ControlSpec.choice("mode", "Server", "ok", "slow", "down"),
        ControlSpec.toggle("signedIn", "Signed in"),
        ControlSpec.text("greeting", "Greeting", 40),
        ControlSpec.action("push", "Send a push"),
      ),
      mapOf(
        "pending" to 3,
        "balance" to 12_500,
        "mode" to "slow",
        "signedIn" to true,
        "greeting" to "Hello from the simulator",
      ),
    ),
  )
}
