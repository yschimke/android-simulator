package ee.schimke.composeai.samples.aiglasses

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.xr.projected.ProjectedContext
import androidx.xr.projected.ProjectedDeviceController
import androidx.xr.projected.experimental.ExperimentalProjectedApi
import kotlinx.coroutines.launch

/** What both displays show, so that each can be seen to reach the other. */
internal object Shared {
  var picked by mutableStateOf("nothing")
}

/**
 * The phone's half: whether glasses are connected, what they report, and the button that starts the
 * screen on them.
 */
@OptIn(ExperimentalProjectedApi::class)
class PhoneActivity : ComponentActivity() {
  private var connected by mutableStateOf(false)
  private var battery by mutableStateOf("unknown")
  private var presses by mutableIntStateOf(0)
  private var ended by mutableIntStateOf(0)
  private var starts by mutableIntStateOf(0)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    // Glasses connect to a phone from Android 16 on.
    if (Build.VERSION.SDK_INT >= 36)
      lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
          ProjectedContext.isProjectedDeviceConnected(this@PhoneActivity, coroutineContext)
            .collect {
              connected = it
              if (it) followBattery()
            }
        }
      }
    setContent {
      PhoneScreen(connected, battery, Shared.picked, ended, presses, ::show, { presses++ })
    }
  }

  @Suppress("DEPRECATION")
  private fun show() {
    startActivityForResult(
      Intent(this, ListActivity::class.java).putExtra("start", ++starts),
      1,
      ProjectedContext.createProjectedActivityOptions(this).toBundle(),
    )
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (resultCode == RESULT_CANCELED) ended++
  }

  private fun followBattery() {
    lifecycleScope.launch {
      ProjectedDeviceController.create(
          ProjectedContext.createProjectedDeviceContext(this@PhoneActivity),
        )
        .addBatteryStateChangedListener {
          battery = "${it.batteryLevel}%" + if (it.isCharging) " charging" else ""
        }
    }
  }
}

@Composable
private fun PhoneScreen(
  connected: Boolean,
  battery: String,
  picked: String,
  ended: Int,
  presses: Int,
  show: () -> Unit,
  press: () -> Unit,
) {
  Column(
    Modifier.safeDrawingPadding().padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("glasses connected: $connected")
    Text("battery: $battery")
    Text("picked on the glasses: $picked")
    Text("ended on the glasses: $ended")
    Button(enabled = connected, onClick = show) { Text("Show on glasses") }
    Button(onClick = press) { Text("Phone presses: $presses") }
  }
}

@Preview(showBackground = true)
@Composable
private fun NoGlassesPreview() {
  PhoneScreen(false, "unknown", "nothing", 0, 0, {}, {})
}

@Preview(showBackground = true)
@Composable
private fun ConnectedPreview() {
  PhoneScreen(true, "80", "Item 2", 1, 0, {}, {})
}
