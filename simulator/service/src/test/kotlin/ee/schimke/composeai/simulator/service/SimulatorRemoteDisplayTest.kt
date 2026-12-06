package ee.schimke.composeai.simulator.service

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class SimulatorRemoteDisplayTest {
  private fun png(vararg bytes: Byte) = Base64.getEncoder().encodeToString(bytes)

  private fun frame(stream: Int, seq: Int, images: String = ""): JsonObject =
    Json.parseToJsonElement(
        """{"format":"displaylist/1","width":10,"height":10,"stream":$stream,"seq":$seq,
        "images":{$images},"ops":[["image",1,null,[0,0,2,2],null]]}""",
      )
      .jsonObject

  /** A frame another reader took, with an image's new pixels, is missed: the next asks anew. */
  @Test
  fun aGapInTheFramesResets() {
    val old = png(1, 2, 3)
    val new = png(4, 5, 6)
    val display = SimulatorRemoteDisplay("/i/")
    val resets = ArrayList<Boolean>()
    // seq 2, with image 1's new pixels, went to another reader.
    val frames =
      ArrayDeque(
        listOf(
          frame(7, 1, """"1":{"png":"$old","width":2,"height":2}"""),
          frame(7, 3),
          frame(8, 1, """"1":{"png":"$new","width":2,"height":2}"""),
          frame(8, 2),
        ),
      )
    val read = { reset: Boolean ->
      resets += reset
      frames.removeFirst()
    }
    assertNotNull(display.document(read))
    assertNotNull(display.document(read))
    assertEquals(listOf(true, false, true), resets)
    val url = assertNotNull(display.images.image("1")).url
    val sha = url.removePrefix("/i/").removeSuffix(".png")
    assertEquals(listOf<Byte>(4, 5, 6), display.images.png(sha)!!.toList())
    // The frame after follows: no reset.
    assertNotNull(display.document(read))
    assertEquals(listOf(true, false, true, false), resets)
  }
}
