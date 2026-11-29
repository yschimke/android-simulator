package ee.schimke.composeai.simulator.net;

/**
 * The host's clock, for code inside the sandbox that measures real time: the network inspector's
 * timings. Outside the sandbox (this package is not acquired), so Robolectric's simulated clock
 * never stands in for it.
 */
public final class HostClock {
  /** The tick every exported timestamp counts from, and the wall-clock time it was. */
  public static final long BASE_NANOS = System.nanoTime();

  public static final long BASE_MILLIS = System.currentTimeMillis();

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
