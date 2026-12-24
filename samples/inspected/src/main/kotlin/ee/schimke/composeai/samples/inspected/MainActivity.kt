package ee.schimke.composeai.samples.inspected

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent { InspectedScreen() }
  }
}

/** A theme with a color and a shape of the app's own, and two fonts. */
@Composable
fun InspectedScreen() {
  MaterialTheme(
    colorScheme = lightColorScheme(primary = Color(0xFF123456)),
    shapes = Shapes(medium = RoundedCornerShape(3.dp)),
  ) {
    Surface {
      Column(Modifier.safeDrawingPadding()) {
        Text("Inspected", style = MaterialTheme.typography.headlineMedium)
        Text("Typewriter", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
      }
    }
  }
}

@Preview
@Composable
private fun InspectedScreenPreview() {
  InspectedScreen()
}
