package ee.schimke.composeai.simulator.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class SimulatorHandoffsTest {
  private var now = 1_000L
  private val handoffs = SimulatorHandoffs(clock = { now }, ttlMillis = 60_000, maxHeld = 2)

  private fun stream(at: Long = now) =
    SimulatorHandoffs.Handoff.Stream("app", at, sessionId = "s1", secret = "secret")

  @Test
  fun `a code is taken once`() {
    val code = handoffs.put(stream())
    assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.take(code))
    assertNull(handoffs.take(code))
  }

  @Test
  fun `codes are unguessable and distinct`() {
    val a = handoffs.put(stream())
    val b = handoffs.put(stream())
    assertNotEquals(a, b)
    assertEquals(32, a.length)
  }

  @Test
  fun `an expired code is refused`() {
    val code = handoffs.put(stream())
    now += 60_001
    assertNull(handoffs.take(code))
  }

  @Test
  fun `when full, the oldest goes`() {
    val first = handoffs.put(stream(at = now))
    now += 1
    val second = handoffs.put(stream(at = now))
    now += 1
    val third = handoffs.put(stream(at = now))
    assertNull(handoffs.take(first))
    assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.take(second))
    assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.take(third))
  }

  @Test
  fun `a resume counts its bytes`() {
    val resume =
      SimulatorHandoffs.Handoff.Resume(
        "app",
        now,
        mode = "phone",
        version = null,
        devices =
          mapOf(SimulatorDevice.PHONE to HandedOver(savedState = "abcd", data = ByteArray(10))),
      )
    assertEquals(true, resume.bytes >= 10)
  }
}
