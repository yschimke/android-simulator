package ee.schimke.composeai.cli.simulator.mcp

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Which of a simulator's interactive views is live, when several show it: a card in the chat and
 * the same viewer in Antigravity's side pane, or cards from earlier launches further up the thread.
 * Each would poll its own live stream of the same screen.
 *
 * The newest view to open claims the simulator, and it stays live while it keeps polling; the
 * others are told which view is live and pause, polling slowly. A view whose polls stop for
 * [staleMs] (its pane closed, its tab hidden) loses the lease to the next view that polls, and a
 * paused view can claim it back ("Show here").
 */
internal class ViewerLease(
  private val staleMs: Long = DEFAULT_STALE_MS,
  private val nanoTime: () -> Long = System::nanoTime,
) {
  private class Lease(var viewer: String, var seenNanos: Long)

  private val leases = ConcurrentHashMap<String, Lease>()

  /** Records a poll by [viewer] on [simulator], and answers which view is live now. */
  fun touch(simulator: String, viewer: String, claim: Boolean): String {
    val now = nanoTime()
    val lease = leases.computeIfAbsent(simulator) { Lease(viewer, now) }
    synchronized(lease) {
      val stale = now - lease.seenNanos > TimeUnit.MILLISECONDS.toNanos(staleMs)
      if (claim || stale || lease.viewer == viewer) {
        lease.viewer = viewer
        lease.seenNanos = now
      }
      return lease.viewer
    }
  }

  fun forget(simulator: String) {
    leases.remove(simulator)
  }

  companion object {
    /** Five live polls (one a second) missed. */
    const val DEFAULT_STALE_MS: Long = 5_000
  }
}
