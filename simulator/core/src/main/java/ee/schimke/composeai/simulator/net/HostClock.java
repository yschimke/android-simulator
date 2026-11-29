package ee.schimke.composeai.simulator.net;

/**
 * The host's clock, for code inside the sandbox that measures real time: the network inspector's
 * timings. Outside the sandbox (this package is not acquired), so Robolectric's simulated clock
 * never stands in for it.
 */
public final class HostClock {
  private HostClock() {}

  /** Monotonic nanoseconds, for durations. */
  public static long nanos() {
    return System.nanoTime();
  }

  /** Wall-clock milliseconds since the epoch, for timestamps. */
  public static long millis() {
    return System.currentTimeMillis();
  }
}
