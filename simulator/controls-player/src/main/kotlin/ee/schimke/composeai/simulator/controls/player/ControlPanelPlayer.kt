package ee.schimke.composeai.simulator.controls.player

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.rcplayer.runtime.RcPlayerEvent
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.ControlPanelDocument.Control

/**
 * A simulator control panel, played: its Remote Compose [document] (a plugin's own, or
 * [ControlPanelDocument.capture]'s) in rc-players' CMP player, with its `rc:input` controls drawn
 * by [controlInputComponents].
 *
 * [namedValues] holds the panel's values as the document's named strings (keep them with
 * [setValues]); [onSet] gets a value a person has finished with, already checked against its
 * control and typed as `controls` `set` takes it, and an action's press as `true`.
 */
@Composable
fun ControlPanelPlayer(
  document: ByteArray,
  controls: Map<String, Control>,
  namedValues: SnapshotStateMap<String, RcNamedValue>,
  onSet: (key: String, value: kotlinx.serialization.json.JsonPrimitive) -> Unit,
  modifier: Modifier = Modifier.fillMaxWidth().height(heightDp(controls.size).dp),
) {
  val latestControls by rememberUpdatedState(controls)
  val latestOnSet by rememberUpdatedState(onSet)
  val inputs =
    remember(document) {
      controlInputComponents { key, raw ->
        val control = latestControls[key] as? Control.Input ?: return@controlInputComponents
        ControlPanelDocument.typedValue(control, raw)?.let { latestOnSet(key, it) }
      }
    }
  RcComposePlayer(
    document,
    modifier = modifier,
    namedValues = namedValues,
    onEvent = { event ->
      if (event is RcPlayerEvent.HostNamedAction && latestControls[event.name] is Control.Action) {
        latestOnSet(event.name, kotlinx.serialization.json.JsonPrimitive(true))
      }
    },
    customComponents = inputs,
  )
}

/** The height of a generated panel document with [controls] controls, in dp. */
fun heightDp(controls: Int): Int = 16 + controls * 64

/**
 * Sets [namedValues] from a panel's `values`, as the document's named strings: each control's value
 * in the spelling its input carries ([ControlPanelDocument.inputValue]).
 */
fun setValues(
  namedValues: SnapshotStateMap<String, RcNamedValue>,
  controls: Map<String, Control>,
  values: kotlinx.serialization.json.JsonObject?,
) {
  for ((key, control) in controls) {
    val value = values?.get(key)
    // An explicit null is a value the panel has cleared; a key left out keeps the one shown.
    if (value is kotlinx.serialization.json.JsonNull) {
      namedValues[key] = RcNamedValue.Text("")
      continue
    }
    ControlPanelDocument.inputValue(control, value)?.let {
      namedValues[key] = RcNamedValue.Text(it)
    }
  }
}
