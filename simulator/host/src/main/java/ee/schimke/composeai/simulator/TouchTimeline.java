package ee.schimke.composeai.simulator;

/**
 * Places a streamed touch's samples on the simulator's clock at the spacing the client saw them.
 *
 * <p>A browser's moves reach the simulator in bursts and gaps: the network bunches them, the socket
 * merges the ones that queue behind a busy cycle, and a slow cycle holds the rest. Stamped with the
 * time each arrived, a steady drag reads as moves 50 to 100 ms apart, and as a finger that stopped
 * before it lifted: Android's and Compose's velocity trackers then see no speed, and a fling does
 * not happen. Stamped with the client's own times (its {@code t}, in its milliseconds), the
 * samples keep the finger's rhythm.
 *
 * <p>The client's times are anchored to the simulator's at the pointer's down. No sample is placed
 * after now: if the client's clock runs ahead, the anchor slides forward so the newest sample is
 * now. Times never go backwards. A sample without a time ({@code NaN}) is now, as before.
 */
final class TouchTimeline {

  private boolean anchored;
  private double clientBase;
  private long deviceBase;
  private long last;

  /** The pointer went down at client time [t] (NaN if unknown); returns its down time, [now]. */
  long down(long now, double t) {
    anchored = !Double.isNaN(t);
    clientBase = t;
    deviceBase = now;
    last = now;
    return now;
  }

  /**
   * The simulator times for samples the client saw at [clientTimes] (oldest first, the event's own
   * last): never after [now], never before the previous sample.
   */
  long[] place(long now, double[] clientTimes) {
    long[] out = new long[clientTimes.length];
    int n = clientTimes.length;
    if (n == 0) return out;
    if (!anchored || Double.isNaN(clientTimes[n - 1])) {
      for (int i = 0; i < n; i++) out[i] = Math.max(last, now);
      last = out[n - 1];
      return out;
    }
    long newest = deviceBase + Math.round(clientTimes[n - 1] - clientBase);
    if (newest > now) deviceBase -= newest - now;
    for (int i = 0; i < n; i++) {
      double t = Double.isNaN(clientTimes[i]) ? clientTimes[n - 1] : clientTimes[i];
      long at = deviceBase + Math.round(t - clientBase);
      at = Math.min(now, Math.max(last, at));
      out[i] = at;
      last = at;
    }
    return out;
  }
}
