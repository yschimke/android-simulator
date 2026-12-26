package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val ProcessDeathTest by testSuite {
  testFixture { ProcessDeathFixture() } asContextForEach
    {
      test("a SIGKILL while the out-of-memory count rose is a memory kill") {
        val death = ProcessDeath.describe(137, before, OomCounters(machine = 8, cgroup = 0))
        assertEquals("SIGKILL", death.signal)
        assertTrue(death.outOfMemory)
        assertTrue("most likely ran out of memory" in death.reason, death.reason)
      }

      test("a cgroup's memory limit counts too") {
        val death = ProcessDeath.describe(137, before, OomCounters(machine = 7, cgroup = 1))
        assertTrue(death.outOfMemory)
      }

      test("a SIGKILL with no out-of-memory kill is only a kill, still hinting at memory") {
        val death = ProcessDeath.describe(137, before, before)
        assertFalse(death.outOfMemory)
        assertTrue("SIGKILL" in death.reason && "memory" in death.reason, death.reason)
        assertFalse(ProcessDeath.describe(137, null, null).outOfMemory, "unknown counters")
      }

      test("an OutOfMemoryError on stderr is out of memory whatever the exit") {
        val death =
          ProcessDeath.describe(
            1,
            before,
            before,
            listOf("Exception in thread \"main\" java.lang.OutOfMemoryError: Java heap space"),
          )
        assertTrue(death.outOfMemory)
        assertNull(death.signal)
        assertTrue("Java heap" in death.reason, death.reason)
      }

      test("GC overhead is heap exhaustion too") {
        val death =
          ProcessDeath.describe(
            1,
            null,
            null,
            listOf("java.lang.OutOfMemoryError: GC overhead limit exceeded"),
          )
        assertTrue("Java heap" in death.reason, death.reason)
      }

      test("an OutOfMemoryError outside the heap is out of memory but asks for no larger heap") {
        for (message in
          listOf(
            "Metaspace",
            "Direct buffer memory",
            "unable to create native thread: possibly out of memory",
          )) {
          val death =
            ProcessDeath.describe(
              1,
              null,
              null,
              listOf("Exception in thread \"io\" java.lang.OutOfMemoryError: $message"),
            )
          assertTrue(death.outOfMemory, message)
          assertFalse(
            "Java heap" in death.reason || "needs a larger heap" in death.reason,
            death.reason,
          )
          assertTrue("OutOfMemoryError: $message" in death.reason, death.reason)
        }
      }

      test("native crashes, other signals and plain exits are told apart") {
        assertTrue("native code" in ProcessDeath.describe(134, before, before).reason)
        assertTrue("native code" in ProcessDeath.describe(139, before, before).reason)
        assertEquals("SIGTERM", ProcessDeath.describe(143, before, before).signal)
        assertEquals(
          "the simulator exited with status 1.",
          ProcessDeath.describe(1, null, null).reason,
        )
        assertEquals("the simulator exited.", ProcessDeath.describe(0, null, null).reason)
      }

      test("the counters are read from vmstat and the cgroup's memory events") {
        val proc = File(dir, "proc").apply { mkdirs() }
        val sys = File(dir, "sys").apply { mkdirs() }
        File(proc, "vmstat").writeText("pgfault 100\noom_kill 3\nnr_free_pages 9\n")
        File(proc, "self").mkdirs()
        File(proc, "self/cgroup").writeText("0::/system.slice/sim-run.service\n")
        File(sys, "system.slice/sim-run.service").mkdirs()
        File(sys, "system.slice/sim-run.service/memory.events")
          .writeText("low 0\nhigh 0\nmax 4\noom 2\noom_kill 2\noom_group_kill 0\n")
        assertEquals(OomCounters(machine = 3, cgroup = 2), OomCounters.read(proc, sys))
      }

      test("counters that cannot be read are null, not an error") {
        val missing = File(dir, "nothing")
        assertEquals(OomCounters(null, null), OomCounters.read(missing, missing))
      }
    }
}

private class ProcessDeathFixture {
  val dir = Files.createTempDirectory("process-death").toFile().apply { deleteOnExit() }

  val before = OomCounters(machine = 7, cgroup = 0)
}
