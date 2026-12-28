package ee.schimke.composeai.simulator.controls.player

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * A native panel document reports its edits as host actions, which [NativePanelPlayer] turns into
 * `controls set` values, and follows the values the host sets back.
 */
val NativePanelPlayerTest by testSuite {
  testFixture { NativePanelPlayerFixture() } asContextForEach
    {
      test("tapping plus and the toggle sends their new values") {
        val controls = NativeControlPanelDocument.controls(panel)
        val document = NativeControlPanelDocument.capture(panel)
        val named = mutableStateMapOf<String, RcNamedValue>()
        setNativeValues(named, controls, panel)
        val sent = mutableListOf<Pair<String, JsonPrimitive>>()
        val height = NativeControlPanelDocument.heightDp(controls)
        val scene = ImageComposeScene(width = 360, height = height, density = Density(1f))
        try {
          scene.setContent {
            NativePanelPlayer(
              document,
              controls,
              named,
              onSet = { key, value ->
                sent += key to value
                // The simulator applies it and reports the panel again, as `controls` does.
                setNativeValues(
                  named,
                  controls,
                  Json.parseToJsonElement("""{"values":{"$key":$value}}""").jsonObject,
                )
              },
              modifier = Modifier.fillMaxSize(),
            )
          }
          var time = 0L
          fun frames(n: Int) =
            repeat(n) {
              scene.render(time)
              time += 16_000_000L
            }
          fun tap(x: Float, y: Float) {
            scene.sendPointerEvent(PointerEventType.Press, Offset(x, y))
            frames(1)
            scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
            frames(4)
          }
          frames(20)
          // The number's row: its label, then − bar + across the bottom; "+" is at the right edge.
          val numberTop = 8f + 32f
          tap(360f - 8f - 8f - 18f, numberTop + 44f)
          tap(360f - 8f - 8f - 18f, numberTop + 44f)
          // The toggle's row is clickable anywhere.
          tap(120f, numberTop + 64f + 32f)
          assertEquals(
            listOf(
              "heartRate" to JsonPrimitive(133),
              "heartRate" to JsonPrimitive(134),
              "paused" to JsonPrimitive(true),
            ),
            sent,
          )
        } finally {
          scene.close()
        }
      }
    }
}

private class NativePanelPlayerFixture {
  val panel =
    Json.parseToJsonElement(
        """{"id":"whs","title":"Health Services","active":true,"controls":[
          {"key":"heartRate","label":"Heart rate","type":"integer","min":30,"max":220,"step":1,"unit":"bpm"},
          {"key":"paused","label":"Paused","type":"toggle"}],
          "values":{"heartRate":132,"paused":false}}""",
      )
      .jsonObject
}
