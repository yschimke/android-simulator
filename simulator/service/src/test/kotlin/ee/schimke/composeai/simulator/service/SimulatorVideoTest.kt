package ee.schimke.composeai.simulator.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimulatorVideoTest {
  private fun frame(seq: Long, key: Boolean = false, codec: String = "h264", bytes: Int = 3) =
    SimulatorSessions.Frame(
      device = SimulatorDevice.PHONE,
      seq = seq,
      pngBase64 = java.util.Base64.getEncoder().encodeToString(ByteArray(bytes)),
      widthPx = 1,
      heightPx = 1,
      digest = "d$seq",
      takenAtMillis = 0,
      codec = codec,
      key = key,
    )

  private fun SimulatorVideo.seqs(after: Long?) = after(after)?.map { it.seq }

  @Test
  fun `each viewer gets the units it has not had`() {
    val video = SimulatorVideo()
    assertNull(video.after(null), "nothing yet: a key unit is needed")
    video.add(frame(1, key = true))
    video.add(frame(2))
    video.add(frame(4))
    assertEquals(listOf(1L, 2, 4), video.seqs(null))
    assertEquals(listOf(2L, 4), video.seqs(1))
    assertEquals(emptyList(), video.seqs(4))
  }

  @Test
  fun `a new key unit serves a viewer that was up to date before it`() {
    val video = SimulatorVideo()
    video.add(frame(1, key = true))
    video.add(frame(2))
    video.add(frame(3, key = true))
    video.add(frame(4))
    assertEquals(listOf(3L, 4), video.seqs(2))
  }

  @Test
  fun `a viewer that would replay too much, or lacks units let go, needs a key unit`() {
    val video = SimulatorVideo()
    video.add(frame(1, key = true))
    for (n in 2L..SimulatorVideo.MAX_REPLAY + 1L) video.add(frame(n))
    assertNull(video.after(null))
    assertEquals(SimulatorVideo.MAX_REPLAY, video.after(1)?.size)

    for (n in 0L..SimulatorVideo.MAX_UNITS) video.add(frame(100 + n))
    assertNull(video.after(1))
    assertEquals(1, video.after(100L + SimulatorVideo.MAX_UNITS - 1)?.size)

    video.add(frame(500, bytes = SimulatorVideo.MAX_CHARS.toInt()))
    video.add(frame(501))
    assertNull(video.after(100L + SimulatorVideo.MAX_UNITS))
    assertEquals(emptyList(), video.seqs(501))
  }

  @Test
  fun `images wait for the viewer sooner than video does`() {
    val images = FrameWindow(maxImages = 2)
    images.sent(frame(1, codec = "jpeg"), now = 0)
    assertFalse(images.full(0))
    images.sent(frame(2, codec = "jpeg"), now = 0)
    assertTrue(images.full(10))
    images.acked(1)
    assertFalse(images.full(10))

    val video = FrameWindow(maxImages = 2)
    for (n in 1L..7) video.sent(frame(n), now = 0)
    assertFalse(video.full(10))
    video.sent(frame(8), now = 0)
    assertTrue(video.full(10))
    video.acked(8)
    assertFalse(video.full(10))

    // As much as the images it stands for: no more of it until some has arrived.
    video.sent(frame(9, bytes = FrameWindow.MAX_VIDEO_BYTES), now = 20)
    assertFalse(video.full(20))
    video.sent(frame(10), now = 20)
    assertTrue(video.full(20))
    // A viewer that never answers is not waited for longer than this.
    assertFalse(video.full(20 + FrameWindow.ACK_TIMEOUT_MILLIS))
  }
}
