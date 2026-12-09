package ee.schimke.composeai.samples.pollserver

import ee.schimke.composeai.rcplayer.editstream.RcStreamEvent
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamReceiver
import ee.schimke.composeai.rcplayer.editstream.RcStreamValue
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The poll card followed as the app follows it, by long-polls from what it holds: a vote posted as
 * the card's host action recomposes it, other people's votes do too, and closing it recomposes it
 * to the results layout, sent as a changeset before the stream ends.
 */
class PollServerTest {
  private fun texts(bytes: ByteArray) =
    RcWireIndex.of(bytes).document().operations.filterIsInstance<RcTextData>().map { it.text }

  @Test
  fun aVoteAndAClosingRecomposeTheCardAndTheStreamEndsOnTheResults() = runBlocking {
    val scope = CoroutineScope(coroutineContext + Job())
    val server = PollServer(scope)
    val host =
      server.start(
        Poll("p1", "Which language next?", listOf("Kotlin" to 10, "Swift" to 5, "Rust" to 5)),
      )
    val player = RcStreamReceiver()
    var documents = 0
    var changesets = 0

    /** One long-poll, as the app makes it: what it holds in, frames out. */
    suspend fun poll(): Boolean {
      val messages =
        host.next(
          held = player.current?.contentHash64 ?: 0L,
          stream = player.stream,
          timeoutMillis = 5_000,
        )
      // Encoded and decoded as the HTTP binding does.
      for (message in RcStreamMessage.decodeFrames(RcStreamMessage.encodeFrames(messages))) {
        message as RcStreamMessage.Downstream
        if (message is RcStreamMessage.Document) documents++
        if (message is RcStreamMessage.Changeset) changesets++
        player.receive(message)
      }
      return messages.size > 1
    }

    suspend fun pollUntil(predicate: (List<String>) -> Boolean) {
      withTimeout(30_000) {
        while (player.current?.let { predicate(texts(it.bytes)) } != true) poll()
      }
    }

    pollUntil { "Which language next?" in it && "50%" in it }
    assertEquals(1, documents, "the first poll gets the whole card")

    // The viewer taps Swift: the player posts host action vote:1.
    host.event(RcStreamEvent.HostNamedAction("vote:1", RcStreamValue.None))
    pollUntil { "✓ Swift" in it }
    assertTrue("21 votes · thanks for voting" in texts(player.current!!.bytes))

    // Others vote.
    server.vote("p1", option = 2, count = 9)
    pollUntil { "30 votes · thanks for voting" in it }

    // Closing: another layout, as a changeset, and then the stream ends.
    server.close("p1")
    pollUntil { "WINNER" in it }
    val final = texts(player.current!!.bytes)
    assertTrue("POLL CLOSED · FINAL RESULTS" in final, "$final")
    assertTrue("Rust" in final, "Rust has 14 of 30 and wins: $final")
    assertTrue(final.none { it.endsWith("tap to vote") || it.endsWith("thanks for voting") })
    withTimeout(10_000) { while (player.endReason == null) poll() }
    assertEquals(RcStreamMessage.END_DONE, player.endReason)
    assertEquals(1, documents, "every later version came as a changeset")
    assertTrue(changesets >= 3, "$changesets")
    scope.cancel()
  }
}
