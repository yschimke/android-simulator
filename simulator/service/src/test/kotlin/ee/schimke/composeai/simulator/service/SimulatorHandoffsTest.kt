package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

val SimulatorHandoffsTest by testSuite {
  testFixture { SimulatorHandoffsFixture() } asContextForEach
    {
      test("a code is taken once") {
        val code = handoffs.put(stream())!!
        assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.take(code))
        assertNull(handoffs.take(code))
      }

      test("codes are unguessable and distinct") {
        val a = handoffs.put(stream())!!
        val b = handoffs.put(stream())!!
        assertNotEquals(a, b)
        assertEquals(32, a.length)
      }

      test("peek leaves the code, and a code given back can be taken again") {
        val code = handoffs.put(stream())!!
        assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.peek(code))
        val taken = handoffs.take(code)!!
        assertNull(handoffs.peek(code))
        handoffs.giveBack(code, taken)
        assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.take(code))
      }

      test("an expired handoff is not given back") {
        val code = handoffs.put(stream())!!
        val taken = handoffs.take(code)!!
        now += 60_001
        handoffs.giveBack(code, taken)
        assertNull(handoffs.peek(code))
      }

      test("an expired code is refused") {
        val code = handoffs.put(stream())!!
        now += 60_001
        assertNull(handoffs.take(code))
      }

      test("when full, the oldest goes") {
        val first = handoffs.put(stream(at = now))!!
        now += 1
        val second = handoffs.put(stream(at = now))!!
        now += 1
        val third = handoffs.put(stream(at = now))!!
        assertNull(handoffs.take(first))
        assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.take(second))
        assertIs<SimulatorHandoffs.Handoff.Stream>(handoffs.take(third))
      }

      test("a resume counts its bytes") {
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

      test("per-actor cap evicts only that actor and never another actor") {
        val capped =
          SimulatorHandoffs(
            clock = { now },
            ttlMillis = 60_000,
            maxHeld = 10,
            maxTotalBytes = 1024,
            maxPerActor = 2,
          )
        val victim = capped.put(resume(100, at = now), actor = "github:victim")!!
        now += 1
        val a1 = capped.put(resume(100, at = now), actor = "github:attacker")!!
        now += 1
        val a2 = capped.put(resume(100, at = now), actor = "github:attacker")!!
        now += 1
        val a3 = capped.put(resume(100, at = now), actor = "github:attacker")!!

        assertNull(capped.peek(a1))
        assertIs<SimulatorHandoffs.Handoff.Resume>(capped.peek(a2))
        assertIs<SimulatorHandoffs.Handoff.Resume>(capped.peek(a3))
        assertIs<SimulatorHandoffs.Handoff.Resume>(capped.peek(victim))
      }

      test("global byte ceiling refuses new handoffs rather than evicting another actor") {
        val capped =
          SimulatorHandoffs(
            clock = { now },
            ttlMillis = 60_000,
            maxHeld = 10,
            maxTotalBytes = 250,
            maxPerActor = 5,
          )
        val victim = capped.put(resume(200, at = now), actor = "github:victim")!!
        now += 1
        // Single handoff larger than total ceiling is rejected.
        assertNull(capped.put(resume(251, at = now), actor = "github:other"))
        // Handoff that would exceed ceiling when only another actor holds bytes is rejected.
        assertNull(capped.put(resume(100, at = now), actor = "github:other"))
        // Victim's handoff remains intact.
        assertIs<SimulatorHandoffs.Handoff.Resume>(capped.take(victim))
        // Once victim redeems, space is freed.
        val other = capped.put(resume(100, at = now), actor = "github:other")
        assertIs<SimulatorHandoffs.Handoff.Resume>(capped.take(other!!))
      }
    }
}

private class SimulatorHandoffsFixture {
  var now = 1_000L

  val handoffs = SimulatorHandoffs(clock = { now }, ttlMillis = 60_000, maxHeld = 2)

  fun stream(at: Long = now) =
    SimulatorHandoffs.Handoff.Stream("app", at, sessionId = "s1", secret = "secret")

  fun resume(bytes: Int, at: Long = now) =
    SimulatorHandoffs.Handoff.Resume(
      "app",
      at,
      mode = "phone",
      version = null,
      devices = mapOf(SimulatorDevice.PHONE to HandedOver(data = ByteArray(bytes))),
    )
}
