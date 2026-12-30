package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

val ChildProcessesTest by testSuite {
  test("a process that dies with its parent outlives the thread that asked for it") {
    val tied = listOf("setpriv", "--pdeathsig", "KILL")
    assumeTrue(
      runCatching { ProcessBuilder(tied + "true").start().waitFor() == 0 }.getOrDefault(false),
      "needs setpriv",
    )
    var process: Process? = null
    thread { process = ChildProcesses.start(ProcessBuilder(tied + listOf("sleep", "60"))) }.join()
    try {
      assertFalse(process!!.waitFor(1, TimeUnit.SECONDS), "it ended with the thread")
    } finally {
      process?.destroyForcibly()
    }
  }

  test("one that cannot start says so, and the next one starts") {
    assertFailsWith<IOException> { ChildProcesses.start(ProcessBuilder("/no/such/program")) }
    assertTrue(ChildProcesses.start(ProcessBuilder("true")).waitFor(10, TimeUnit.SECONDS))
  }
}
