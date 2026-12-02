package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.compose.rcInputComponents
import ee.schimke.composeai.rcplayer.runtime.RcInputDrafts
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jetbrains.skia.EncodedImageFormat

/**
 * The desktop Controls window's player: rc-players' CMP player draws a generated control panel
 * document, with the simulator's values set as its named values.
 */
class ControlPanelPlayerTest {
  private val whs =
    Json.parseToJsonElement(
        """
        {"id":"whs","title":"Health Services","active":true,
         "controls":[
          {"key":"heartRate","label":"Heart rate","type":"integer","min":30,"max":220,"step":1,"unit":"bpm"},
          {"key":"steps","label":"Steps today","type":"integer","min":0,"max":100000,"step":1},
          {"key":"paused","label":"Paused","type":"toggle"}
         ],
         "values":{"heartRate":72,"steps":4200,"paused":false}}
        """,
      )
      .jsonObject

  @Test
  fun drawsAGeneratedPanelWithItsNamedValues() {
    val bytes = ControlPanelDocument.capture(whs)
    val named = mutableStateMapOf<String, RcNamedValue>("steps" to RcNamedValue.Text("12345"))
    val scene = ImageComposeScene(width = 720, height = 480, density = Density(2f))
    try {
      scene.setContent {
        RcComposePlayer(
          bytes,
          modifier = Modifier.fillMaxSize(),
          namedValues = named,
          customComponents = rcInputComponents(RcInputDrafts(), editable = true),
        )
      }
      var image = scene.render(0)
      // The player prepares a document before its first frame: render until it has drawn.
      for (frame in 1..20) {
        image = scene.render(frame * 16_000_000L)
      }
      val png = image.encodeToData(EncodedImageFormat.PNG)!!.bytes
      val out = File(System.getProperty("controls.render.dir", "build/controls-render"))
      out.mkdirs()
      File(out, "whs.png").writeBytes(png)
      val bitmap = org.jetbrains.skia.Bitmap.makeFromImage(image)
      val first = bitmap.getColor(1, 1)
      var differing = 0
      for (y in 0 until bitmap.height step 8) for (x in 0 until bitmap.width step 8) {
        if (bitmap.getColor(x, y) != first) differing++
      }
      assertTrue(differing > 50, "the panel drew something: $differing sampled pixels differ")
    } finally {
      scene.close()
    }
  }
}
