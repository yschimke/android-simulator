package ee.schimke.composeai.cli.simulator.mcp

import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

val ViewerLeaseTest by testSuite {
  testFixture { ViewerLeaseFixture() } asContextForEach
    {
      test("the newest view to claim is live, and the older one is told so") {
        assertEquals("card", lease.touch("sim-1", "card", claim = true))
        nowMs += 1_000
        assertEquals("pane", lease.touch("sim-1", "pane", claim = true))
        nowMs += 1_000
        assertEquals("pane", lease.touch("sim-1", "card", claim = false))
        assertEquals("pane", lease.touch("sim-1", "pane", claim = false))
      }

      test("a live view that stops polling loses the lease to the next poll") {
        lease.touch("sim-1", "card", claim = true)
        lease.touch("sim-1", "pane", claim = true)
        nowMs += 4_000
        assertEquals("pane", lease.touch("sim-1", "card", claim = false))
        nowMs += 2_000 // the pane last polled 6 s ago: closed
        assertEquals("card", lease.touch("sim-1", "card", claim = false))
      }

      test("a paused view takes the lease back by claiming, and simulators are separate") {
        lease.touch("sim-1", "card", claim = true)
        lease.touch("sim-1", "pane", claim = true)
        assertEquals("card", lease.touch("sim-1", "card", claim = true))
        assertEquals("pane", lease.touch("sim-2", "pane", claim = false))
        lease.forget("sim-1")
        assertEquals("other", lease.touch("sim-1", "other", claim = false))
      }
    }
}

private class ViewerLeaseFixture {
  var nowMs = 0L

  val lease = ViewerLease(staleMs = 5_000, nanoTime = { TimeUnit.MILLISECONDS.toNanos(nowMs) })
}
