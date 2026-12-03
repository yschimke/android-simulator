package ee.schimke.composeai.simulator.controls.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.runtime.RcHostActionValue
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.rcplayer.runtime.RcPlayerEvent
import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * PROTOTYPE: plays a panel that is a whole Remote Compose document ([NativeControlPanelDocument]):
 * the plugin's own, or the default. The host only keeps the document's named values in step with
 * the panel ([setNativeValues]) and sends what it reports: a host action named for a control's key
 * becomes `controls set` ([onSet]). The one custom component is free text's `rc:input/text`.
 */
@Composable
fun NativePanelPlayer(
  document: ByteArray,
  controls: List<NativeControlPanelDocument.Control>,
  namedValues: SnapshotStateMap<String, RcNamedValue>,
  onSet: (key: String, value: JsonPrimitive) -> Unit,
  modifier: Modifier = Modifier,
) {
  val latestControls by rememberUpdatedState(controls)
  val latestOnSet by rememberUpdatedState(onSet)
  val text =
    remember(document) {
      controlInputComponents { key, raw ->
        NativeControlPanelDocument.editOf(latestControls, key, raw)?.let { latestOnSet(key, it) }
      }
    }
  RcComposePlayer(
    document,
    modifier = modifier,
    namedValues = namedValues,
    onEvent = { event ->
      if (event is RcPlayerEvent.HostNamedAction) {
        val value: Any? =
          when (val v = event.value) {
            is RcHostActionValue.FloatValue -> v.value
            is RcHostActionValue.IntegerValue -> v.value
            is RcHostActionValue.TextValue -> v.value
            else -> null
          }
        NativeControlPanelDocument.editOf(latestControls, event.name, value)?.let {
          latestOnSet(event.name, it)
        }
      }
    },
    customComponents = text,
  )
}

/** Sets [namedValues] from [panel] (`{title, active, values}`), as typed named values. */
fun setNativeValues(
  namedValues: SnapshotStateMap<String, RcNamedValue>,
  controls: List<NativeControlPanelDocument.Control>,
  panel: JsonObject,
) {
  for ((name, value) in NativeControlPanelDocument.namedValues(controls, panel)) {
    namedValues[name] =
      when (value) {
        is Float -> RcNamedValue.FloatValue(value)
        is Boolean -> RcNamedValue.BooleanValue(value)
        is Int -> RcNamedValue.Integer(value)
        else -> RcNamedValue.Text(value.toString())
      }
  }
}
