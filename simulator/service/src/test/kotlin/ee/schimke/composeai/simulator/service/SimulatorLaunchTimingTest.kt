package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A launch's phases: its progress, and the timings logged and learned from it. */
val SimulatorLaunchTimingTest by testSuite {
  testFixture { SimulatorLaunchTimingFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("a phase running over its time eases towards its end without a kink") {
        val t = SimulatorLaunchTimeline::easedShare
        assertEquals(0.5, t(0.5))
        assertTrue(abs(t(0.8) - 0.8) < 1e-9, "continuous where the ease begins")
        assertTrue(abs((t(0.8001) - t(0.8)) / 0.0001 - 1) < 1e-3, "and at the same slope")
        assertTrue(t(5.0) < 1.0)
        assertTrue(t(5.0) > t(2.0))
      }

      test("progress only moves forward, phase by phase, and not while queued") {
        val timeline = SimulatorLaunchTimeline(0)
        assertNull(timeline.progress(500), "the queue is others' boots")
        timeline.enter(SimulatorBootPhase.STARTING, 1_000)
        timeline.reach(SimulatorDevice.PHONE, SimulatorBootPhase.JVM, phone, 1_200)
        val seen = mutableListOf<Double>()
        var t = 1_200L
        for (phase in
          listOf(
            SimulatorBootPhase.SANDBOX,
            SimulatorBootPhase.APPLICATION,
            SimulatorBootPhase.FIRST_ACTIVITY,
            SimulatorBootPhase.SETUP,
          )) {
          // Each phase overruns its expected time threefold before the next begins.
          repeat(10) {
            t += (timeline.expected[timeline.phase()] ?: 1_000) * 3 / 10
            seen += timeline.progress(t)!!.fraction
          }
          timeline.reach(SimulatorDevice.PHONE, phase, phone, t)
          seen += timeline.progress(t)!!.fraction
        }
        assertEquals(seen, seen.sorted(), "never backwards: $seen")
        assertTrue(seen.last() < 1.0)
        assertEquals(SimulatorBootPhase.SETUP, timeline.phase())
        assertTrue(timeline.finish("live", t + 100))
        assertNull(timeline.progress(t + 200))
      }

      test("a conversion joining the launch does not take progress back") {
        val timeline = SimulatorLaunchTimeline(0)
        timeline.enter(SimulatorBootPhase.STARTING, 0)
        val before = timeline.progress(500)!!.fraction
        timeline.enter(SimulatorBootPhase.CONVERTING, 500)
        val seen =
          listOf(before) + (500L..60_500L step 5_000).map { timeline.progress(it)!!.fraction }
        assertEquals(seen, seen.sorted(), "never backwards: $seen")
        assertTrue(seen.last() > before, "and it moves on as the conversion runs: $seen")
      }

      test("conversion counts only for a launch that converts") {
        val plain = SimulatorLaunchTimeline(0).apply { enter(SimulatorBootPhase.STARTING, 0) }
        val converting =
          SimulatorLaunchTimeline(0).apply {
            enter(SimulatorBootPhase.STARTING, 0)
            enter(SimulatorBootPhase.CONVERTING, 0)
          }
        val total = SimulatorBootPhase.COUNTED.sumOf { it.defaultMillis }
        assertEquals(
          total - SimulatorBootPhase.CONVERTING.defaultMillis,
          plain.progress(0)!!.remainingMillis,
        )
        assertEquals(
          total - SimulatorBootPhase.STARTING.defaultMillis,
          converting.progress(500)!!.remainingMillis + 500,
        )
      }

      test("launches are logged, read back, and learned from") {
        val log = File(dir.toFile(), "launches.jsonl")
        val timings = SimulatorLaunchTimings(log, onLog = {})
        fun record(id: String, sandbox: Long, outcome: String = "live") =
          SimulatorLaunchRecordV1(
            sessionId = id,
            appId = "demo",
            mode = "phone",
            devices = listOf("phone"),
            outcome = outcome,
            startedAtEpochMillis = 0,
            totalMillis = sandbox,
            lastPhase = "sandbox",
            phases =
              listOf(
                SimulatorLaunchPhaseV1("queued", 0, 0),
                SimulatorLaunchPhaseV1("sandbox", 0, sandbox),
                SimulatorLaunchPhaseV1("live", sandbox, null),
              ),
          )
        timings.record(record("a", 10_000))
        timings.record(record("b", 20_000))
        timings.record(record("c", 90_000, outcome = "failed"))
        val expected = 10_000 + SimulatorLaunchTimings.ALPHA * 10_000
        assertEquals(
          expected.toLong(),
          timings.expected("demo", SimulatorMode.PHONE, wake = false)[SimulatorBootPhase.SANDBOX],
          "a failed launch is kept, not learned from",
        )
        assertEquals(
          SimulatorBootPhase.JVM.defaultMillis,
          timings.expected("demo", SimulatorMode.PHONE, wake = false)[SimulatorBootPhase.JVM],
        )
        assertEquals(3, log.readLines().size)

        val reread = SimulatorLaunchTimings(log, onLog = {})
        assertEquals(listOf("c", "b", "a"), reread.snapshot().launches.map { it.sessionId })
        assertEquals(
          mapOf("sandbox" to expected.toLong()),
          reread.snapshot().expectedMillis["demo/phone"],
        )
        assertEquals(
          expected.toLong(),
          reread.expected("demo", SimulatorMode.PHONE, wake = true)[SimulatorBootPhase.SANDBOX],
          "a wake with no history of its own goes by fresh launches'",
        )
      }
    }
}

private class SimulatorLaunchTimingFixture {
  val dir: Path = createTempDirectory()

  val phone = listOf(SimulatorDevice.PHONE)
}
