package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamReceiver
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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

  /** Another display's frames are another stream: each switch asks anew, its images all sent. */
  @Test
  fun anotherDisplayResets() {
    val a = png(1, 1, 1)
    val b = png(2, 2, 2)
    val display = SimulatorRemoteDisplay("/i/")
    val resets = ArrayList<Boolean>()
    val frames =
      ArrayDeque(
        listOf(
          frame(1, 1, """"1":{"png":"$a","width":2,"height":2}"""),
          // The view switched to display B, whose image 1 is other pixels.
          frame(2, 5),
          frame(3, 1, """"1":{"png":"$b","width":2,"height":2}"""),
          // And back to A, whose image 1 it already sent before.
          frame(1, 2),
          frame(4, 1, """"1":{"png":"$a","width":2,"height":2}"""),
        ),
      )
    val read = { reset: Boolean ->
      resets += reset
      frames.removeFirst()
    }
    repeat(3) { assertNotNull(display.document(read)) }
    assertEquals(listOf(true, false, true, false, true), resets)
    val sha = display.images.image("1")!!.url.removePrefix("/i/").removeSuffix(".png")
    assertEquals(listOf<Byte>(1, 1, 1), display.images.png(sha)!!.toList())
  }

  /**
   * A viewer of the screen's stream gets the first document whole and the next as a changeset, and
   * rebuilds from it the document the service wrote.
   */
  @Test
  fun aStreamSendsTheNextScreenAsAChangeset() {
    val image = png(1, 2, 3)
    fun screen(seq: Int, x: Int): JsonObject =
      Json.parseToJsonElement(
          """{"format":"displaylist/1","width":10,"height":10,"stream":1,"seq":$seq,
          "images":{${if (seq == 1) """"1":{"png":"$image","width":2,"height":2}""" else ""}},
          "ops":[["image",1,null,[$x,0,${x + 2},2],null]]}""",
        )
        .jsonObject
    val display = SimulatorRemoteDisplay("/i/")
    val sender = display.connect()
    val player = RcStreamReceiver()
    var shown: RcStreamReceiver.Update? = null
    // Delivers what the service sent, and answers as the page does: its Hello, then each Ack.
    fun deliver(messages: List<RcStreamMessage.Downstream>?): List<RcStreamMessage.Downstream> {
      val received = ArrayList<RcStreamMessage.Downstream>()
      var next = messages.orEmpty()
      while (next.isNotEmpty()) {
        val replies = ArrayList<RcStreamMessage.Downstream>()
        for (message in next) {
          received += message
          val update = player.receive(message)
          if (update.version != null) shown = update
          for (up in update.upstream) replies += display.locked { sender.onUpstream(up) }
          update.version
            ?.let { player.ack(update) }
            ?.let { ack -> replies += display.locked { sender.onUpstream(ack) } }
        }
        next = replies
      }
      return received
    }

    val frames = ArrayDeque(listOf(screen(1, 0), screen(2, 4)))
    val read = { _: Boolean -> frames.removeFirst() }
    deliver(display.locked { sender.start() })
    val first = deliver(display.publish(sender, read))
    assertTrue(first.single() is RcStreamMessage.Document, "the first screen is sent whole")
    val written = SimulatorRemoteDisplay("/i/").document { screen(1, 0) }!!
    assertEquals(written.toList(), shown!!.version!!.bytes.toList())

    val second = deliver(display.publish(sender, read))
    assertTrue(second.single() is RcStreamMessage.Changeset, "the next screen is a changeset")
    val moved = SimulatorRemoteDisplay("/i/")
    moved.document { screen(1, 0) }
    assertEquals(
      moved.document { screen(2, 4) }!!.toList(),
      shown!!.version!!.bytes.toList(),
    )
    display.locked { sender.close() }
  }

  /**
   * A screen written before any viewer's stream asks (the session just came up) is what a stream
   * that opens after starts with, without asking the device; once written, it is not written again.
   */
  @Test
  fun aPrewarmedScreenIsSentAsAStreamOpens() {
    val image = png(1, 2, 3)
    val screen =
      Json.parseToJsonElement(
          """{"format":"displaylist/1","width":10,"height":10,"stream":1,"seq":1,
          "images":{"1":{"png":"$image","width":2,"height":2}},
          "ops":[["image",1,null,[0,0,2,2],null]]}""",
        )
        .jsonObject
    val display = SimulatorRemoteDisplay("/i/")
    var reads = 0
    assertTrue(
      display.prewarm { _ ->
        reads++
        screen
      },
    )
    assertTrue(
      !display.prewarm { _ ->
        reads++
        screen
      },
      "a second prewarm writes nothing",
    )
    assertEquals(1, reads)

    val sender = display.connect()
    val player = RcStreamReceiver()
    var shown: RcStreamReceiver.Update? = null
    val received = ArrayList<RcStreamMessage.Downstream>()
    var next = display.locked { sender.start() }
    while (next.isNotEmpty()) {
      val replies = ArrayList<RcStreamMessage.Downstream>()
      for (message in next) {
        received += message
        val update = player.receive(message)
        if (update.version != null) shown = update
        for (up in update.upstream) replies += display.locked { sender.onUpstream(up) }
        update.version
          ?.let { player.ack(update) }
          ?.let { ack -> replies += display.locked { sender.onUpstream(ack) } }
      }
      next = replies
    }
    assertEquals(1, reads, "the stream opened on the prewarmed screen, not a new one")
    assertTrue(received.any { it is RcStreamMessage.Document }, "sent whole as the stream opens")
    val written = SimulatorRemoteDisplay("/i/").document { screen }!!
    assertEquals(written.toList(), shown!!.version!!.bytes.toList())
    display.locked { sender.close() }
  }

  /** A new frame of the device wakes each stream watching its display, until that one stops. */
  @Test
  fun aChangedScreenWakesItsStreams() {
    val display = SimulatorRemoteDisplay("/i/")
    var first = 0
    var second = 0
    val a = display.watch { first++ }
    val b = display.watch { second++ }
    display.changed()
    a.close()
    display.changed()
    b.close()
    display.changed()
    assertEquals(1, first)
    assertEquals(2, second)
  }
}
