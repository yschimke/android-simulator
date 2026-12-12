package ee.schimke.composeai.simulator;

import android.os.SystemClock;
import ee.schimke.composeai.simulator.net.HostClock;
import java.time.Duration;
import org.robolectric.shadows.ShadowPausedSystemClock;

/**
 * Starts the simulated monotonic clock ({@code System.nanoTime()}, {@code SystemClock.uptimeMillis()}
 * and the main {@code Looper}'s time) level with the host's {@code CLOCK_MONOTONIC}, which an APK's
 * native code reads directly.
 *
 * <p>On a device the two are one clock, and engines mix them: Unity's player computes unscaled time
 * from a frame time the Java side hands it and its own {@code CLOCK_MONOTONIC} reads. Robolectric's
 * clock starts at 100 ms, so every frame of Alto's Odyssey (Unity 2021.3) looked to end thousands of
 * seconds before it began: {@code Time.unscaledDeltaTime} was Unity's minimum, 0.00001 s, its splash
 * screen's fades (LeanTween, on unscaled time) never finished, and the game stayed on a black mask.
 *
 * <p>The clock only moves forward, so a second call, or one after the simulated clock has passed
 * the host's, changes nothing.
 */
public final class MonotonicClock {

  private MonotonicClock() {}

  /** How far a simulated clock at [simNanos] moves to stand level with the host's at [hostNanos]. */
  static long catchUpNanos(long hostNanos, long simNanos) {
    return Math.max(0L, hostNanos - simNanos);
  }

  /** Moves the simulated monotonic clock up to the host's, if it is behind. */
  public static void alignWithHost() {
    long behind = catchUpNanos(HostClock.nanos(), SystemClock.uptimeMillis() * 1_000_000L);
    if (behind > 0) ShadowPausedSystemClock.advanceBy(Duration.ofNanos(behind));
  }
}
