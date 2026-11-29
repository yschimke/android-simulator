package ee.schimke.composeai.samples.accessibility

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp

/**
 * The views screen's settings counterpart in Compose. With [ViewsActivity.EXTRA_FAULTY] a second
 * icon loses its label and its 48dp touch target, and a caption is drawn in low contrast.
 */
class ComposeActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val faulty = intent.getBooleanExtra(ViewsActivity.EXTRA_FAULTY, false)
    setContent { MaterialTheme { Settings(faulty) } }
  }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Settings(faulty: Boolean) {
  var wifi by remember { mutableStateOf(false) }
  var volume by remember { mutableIntStateOf(5) }
  Column(
    Modifier.fillMaxSize().background(Color.White).padding(16.dp).semantics {
      testTagsAsResourceId = true
    },
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      "Settings",
      style = MaterialTheme.typography.headlineMedium,
      color = Color.Black,
      modifier = Modifier.semantics { heading() },
    )
    Row(Modifier.testTag("wifiRow")) {
      Text("Wi-Fi", color = Color.Black, modifier = Modifier.padding(end = 16.dp))
      Switch(checked = wifi, onCheckedChange = { wifi = it }, modifier = Modifier.testTag("wifi"))
    }
    Row {
      IconButton(onClick = { volume-- }, modifier = Modifier.testTag("down")) {
        Icon(
          painterResource(android.R.drawable.arrow_down_float),
          contentDescription = "Volume down",
        )
      }
      Text(
        "Volume $volume",
        color = Color.Black,
        modifier = Modifier.testTag("volume").semantics { stateDescription = "$volume of 10" },
      )
      if (faulty) {
        Box(
          Modifier.size(20.dp).background(Color.Gray).clickable { volume++ }.testTag("up"),
        )
      } else {
        IconButton(onClick = { volume++ }, modifier = Modifier.testTag("up")) {
          Icon(painterResource(android.R.drawable.arrow_up_float), contentDescription = "Volume up")
        }
      }
    }
    Button(
      onClick = {
        wifi = false
        volume = 5
      },
      modifier = Modifier.testTag("reset"),
    ) {
      Text("Reset")
    }
    if (faulty) Text("Changes save automatically", color = Color(0xFFE0E0E0))
  }
}
