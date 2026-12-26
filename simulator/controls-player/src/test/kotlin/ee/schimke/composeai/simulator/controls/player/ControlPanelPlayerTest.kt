package ee.schimke.composeai.simulator.controls.player

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jetbrains.skia.EncodedImageFormat

/**
 * The desktop Controls window's player: rc-players' CMP player draws a generated control panel
 * document, with the simulator's values set as its named values.
 */
val ControlPanelPlayerTest by testSuite {
  testFixture { ControlPanelPlayerFixture() } asContextForEach
    {
      test("draws a generated panel with its named values") {
        val bytes = ControlPanelDocument.capture(whs)
        val named = mutableStateMapOf<String, RcNamedValue>("steps" to RcNamedValue.Text("12345"))
        val scene = ImageComposeScene(width = 720, height = 480, density = Density(2f))
        try {
          scene.setContent {
            RcComposePlayer(
              bytes,
              modifier = Modifier.fillMaxSize(),
              namedValues = named,
              customComponents = controlInputComponents { _, _ -> },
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

      /**
       * The slider's tap handler outlives its first composition: after the simulator takes a new
       * value, tapping back to the old one must still be sent.
       */
      test("a slider sends a return to its first value") {
        val heart =
          Json.parseToJsonElement(
              """{"id":"whs","controls":[
            {"key":"heartRate","label":"Heart rate","type":"integer","min":0,"max":100,"step":1}],
            "values":{"heartRate":50}}""",
            )
            .jsonObject
        val bytes = ControlPanelDocument.capture(heart)
        val named = mutableStateMapOf<String, RcNamedValue>("heartRate" to RcNamedValue.Text("50"))
        val sent = mutableListOf<String>()
        val scene = ImageComposeScene(width = 360, height = 80, density = Density(1f))
        try {
          scene.setContent {
            RcComposePlayer(
              bytes,
              modifier = Modifier.fillMaxSize(),
              namedValues = named,
              customComponents =
                controlInputComponents { key, raw ->
                  sent += raw
                  // The simulator applies it and reports it back, as `controls` does.
                  named[key] = RcNamedValue.Text(raw)
                },
            )
          }
          var time = 0L
          fun frames(n: Int) =
            repeat(n) {
              scene.render(time)
              time += 16_000_000L
            }
          fun tap(x: Float) {
            val y = 8f + 8f + 20f + 12f // padding, column padding, caption, half the track
            scene.sendPointerEvent(PointerEventType.Press, Offset(x, y))
            frames(1)
            scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
            frames(4)
          }
          frames(20)
          val width = 360f - 2 * 8f - 2 * 8f
          tap(16f + width * 0.9f)
          tap(16f + width * 0.5f)
          assertEquals(2, sent.size, "both taps were sent: $sent")
          assertEquals("50", sent.last())
        } finally {
          scene.close()
        }
      }

      test("a null value clears its input but a missing one keeps it") {
        val panel =
          Json.parseToJsonElement(
              """{"id":"p","controls":[
            {"key":"a","label":"A","type":"integer","min":0,"max":10,"step":1},
            {"key":"b","label":"B","type":"integer","min":0,"max":10,"step":1}],
            "values":{"a":3,"b":4}}""",
            )
            .jsonObject
        val controls = ControlPanelDocument.controls(panel).associateBy { it.key }
        val named = mutableStateMapOf<String, RcNamedValue>()
        setValues(named, controls, panel["values"]!!.jsonObject)
        setValues(named, controls, Json.parseToJsonElement("""{"a":null}""").jsonObject)
        assertEquals(RcNamedValue.Text(""), named["a"])
        assertEquals(RcNamedValue.Text("4"), named["b"])
      }
    }
}

private class ControlPanelPlayerFixture {
  val whs =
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
}
