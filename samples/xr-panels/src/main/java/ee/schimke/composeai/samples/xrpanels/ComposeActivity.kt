package ee.schimke.composeai.samples.xrpanels

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.xr.compose.platform.LocalSession
import androidx.xr.compose.platform.LocalSpatialCapabilities
import androidx.xr.compose.spatial.Orbiter
import androidx.xr.compose.spatial.OrbiterPosition
import androidx.xr.compose.spatial.Subspace
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.SpatialRow
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.height
import androidx.xr.compose.subspace.layout.width
import androidx.xr.scenecore.scene

/**
 * The same ideas with Compose for XR: two spatial panels in a row in Full Space, the second with an
 * orbiter; plain UI in Home Space.
 */
class ComposeActivity : ComponentActivity() {
  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    setContent {
      if (LocalSpatialCapabilities.current.isSpatialUiEnabled) {
        Subspace {
          SpatialRow {
            SpatialPanel(SubspaceModifier.width(420.dp).height(360.dp)) { Counter("First") }
            SpatialPanel(SubspaceModifier.width(420.dp).height(360.dp)) {
              Counter("Second")
              Orbiter(OrbiterPosition.BottomCenter()) { Surface { Text("Orbiter") } }
            }
          }
        }
      } else {
        val session = LocalSession.current
        HomeSpace(onExpand = { session?.scene?.requestFullSpaceMode() })
      }
    }
  }
}

@Composable
private fun HomeSpace(onExpand: () -> Unit) {
  Surface {
    Column {
      Text("Compose in Home Space")
      Button(onExpand) { Text("Expand") }
    }
  }
}

/** What each panel shows in Full Space. */
@Composable
private fun Counter(name: String) {
  var count by remember { mutableIntStateOf(0) }
  Surface {
    Column {
      Text("$name $count")
      Button({ count++ }) { Text("Add to $name") }
    }
  }
}

@Preview
@Composable
private fun HomeSpacePreview() {
  HomeSpace(onExpand = {})
}

@Preview(widthDp = 420, heightDp = 360)
@Composable
private fun PanelPreview() {
  Counter("First")
}
