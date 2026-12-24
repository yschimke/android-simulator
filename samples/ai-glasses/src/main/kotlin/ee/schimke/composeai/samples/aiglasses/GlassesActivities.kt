package ee.schimke.composeai.samples.aiglasses

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.xr.glimmer.Button
import androidx.xr.glimmer.GlimmerTheme
import androidx.xr.glimmer.ListItem
import androidx.xr.glimmer.Text
import androidx.xr.glimmer.list.GlimmerLazyColumn
import androidx.xr.projected.ProjectedActivityCompat
import androidx.xr.projected.ProjectedContext
import androidx.xr.projected.ProjectedDisplayController
import androidx.xr.projected.experimental.ExperimentalProjectedApi
import kotlinx.coroutines.launch

/**
 * On the glasses: a list, which a swipe moves the focus in and a tap picks from; and what the
 * glasses tell this screen.
 */
@OptIn(ExperimentalProjectedApi::class)
class ListActivity : ComponentActivity() {
  private var visuals by mutableStateOf("unknown")
  private var camera by mutableIntStateOf(0)
  private var starts by mutableIntStateOf(0)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    starts = intent.getIntExtra("start", 0)
    val projected = ProjectedContext.isProjectedDeviceContext(this)
    val device = if (projected) ProjectedContext.getProjectedDeviceName(this) else "not projected"
    val touch = resources.configuration.touchscreen != Configuration.TOUCHSCREEN_NOTOUCH
    val size = resources.displayMetrics.run { "${widthPixels}x$heightPixels" }
    if (projected)
      lifecycleScope.launch {
        ProjectedDisplayController.create(this@ListActivity).addPresentationModeChangedListener {
          visuals =
            if (it.hasPresentationMode(ProjectedDisplayController.PresentationMode.VISUALS_ON)) "on"
            else "off"
        }
        ProjectedActivityCompat.create(this@ListActivity).addProjectedInputEventListener {
          camera++
        }
      }
    setContent {
      ListScreen(
        "start $starts, $size, $device",
        "visuals $visuals, camera $camera, ${if (touch) "touch" else "no touch"}",
        ::pick,
      )
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    starts = intent.getIntExtra("start", 0)
  }

  // With no display named: it goes to the display of the activity that starts it.
  private fun pick(item: Int) {
    Shared.picked = "Item $item"
    startActivity(Intent(this, DetailActivity::class.java).putExtra("item", item))
  }
}

class DetailActivity : ComponentActivity() {
  private var made = 0

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putInt("made", made)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    made = (savedInstanceState?.getInt("made") ?: 0) + 1
    val width = resources.displayMetrics.widthPixels
    val where =
      if (ContextCompat.getDisplayOrDefault(this).displayId == 0) "of the phone"
      else "of the glasses"
    val item = intent.getIntExtra("item", -1)
    setContent { DetailScreen("made $made, $width on display $where", item, ::recreate, ::finish) }
  }
}

@Composable
private fun ListScreen(first: String, second: String, pick: (Int) -> Unit) {
  GlimmerTheme {
    Column(
      Modifier.fillMaxSize().background(Color.Black).padding(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Text(first, style = GlimmerTheme.typography.caption)
      Text(second, style = GlimmerTheme.typography.caption)
      GlimmerLazyColumn(Modifier.weight(1f).fillMaxWidth()) {
        items(8) { i -> ListItem(onClick = { pick(i) }) { Text("Item $i") } }
      }
    }
  }
}

@Composable
private fun DetailScreen(made: String, item: Int, again: () -> Unit, done: () -> Unit) {
  GlimmerTheme {
    Column(Modifier.fillMaxSize().background(Color.Black).padding(24.dp)) {
      Text(made)
      Text("Details of item $item")
      Button(onClick = again) { Text("Again") }
      Button(onClick = done) { Text("Done") }
    }
  }
}

@Preview(device = "spec:width=450dp,height=394dp,dpi=160")
@Composable
private fun ListPreview() {
  ListScreen("start 1, 450x394, Glasses", "visuals on, camera 0, no touch", {})
}

@Preview(device = "spec:width=450dp,height=394dp,dpi=160")
@Composable
private fun DetailPreview() {
  DetailScreen("made 1, 450 on display of the glasses", 2, {}, {})
}
