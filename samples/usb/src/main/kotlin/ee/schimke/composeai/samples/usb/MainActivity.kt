package ee.schimke.composeai.samples.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

/** The USB devices plugged into the phone, as `UsbManager` lists them, kept current. */
class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent { MaterialTheme { UsbDevices() } }
  }
}

/** What the screen shows of a device: its product name, ids and the device's name. */
data class Attached(val title: String, val ids: String, val name: String)

fun UsbDevice.attached(): Attached =
  Attached(
    title = productName ?: "USB device",
    ids = "%04X:%04X".format(vendorId, productId),
    name = deviceName,
  )

@Composable
fun UsbDevices() {
  val context = LocalContext.current
  val usb = remember { context.getSystemService(UsbManager::class.java) }
  fun read() = usb.deviceList.values.map { it.attached() }.sortedBy { it.name }
  var devices by remember { mutableStateOf(read()) }
  var last by remember { mutableStateOf<String?>(null) }
  DisposableEffect(usb) {
    // The device list is current when the broadcast comes: re-read it, and say what changed.
    val receiver =
      object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          devices = read()
          @Suppress("DEPRECATION")
          val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
          val title = device?.attached()?.title ?: "A device"
          last =
            when (intent.action) {
              UsbManager.ACTION_USB_DEVICE_ATTACHED -> "$title attached"
              else -> "$title detached"
            }
        }
      }
    val filter =
      IntentFilter().apply {
        addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
      }
    ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    onDispose { context.unregisterReceiver(receiver) }
  }
  Column(
    Modifier.fillMaxSize().background(Color.White).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text("USB devices", style = MaterialTheme.typography.headlineSmall)
    if (devices.isEmpty()) Text("No USB devices")
    for (device in devices) {
      Column {
        Text(device.title, style = MaterialTheme.typography.titleMedium)
        Text(device.ids, style = MaterialTheme.typography.bodyMedium)
        Text(device.name, style = MaterialTheme.typography.bodySmall)
      }
    }
    last?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
  }
}
