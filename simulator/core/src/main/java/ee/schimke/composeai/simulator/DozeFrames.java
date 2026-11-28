package ee.schimke.composeai.simulator;

import java.time.Duration;
import org.robolectric.shadows.ShadowChoreographer;

/**
 * Slower frames while the screen dozes or is off, as a watch's display does in ambient: with
 * {@code composeai.simulator.dozeFrameMs} set (the desk clock sets 1000), Choreographer's frame
 * interval is that long until the screen is on again, and then what it was.
 *
 * <p>Robolectric's simulator loop re-posts a frame callback every frame, so it turns 60 times a
 * second whether anything draws or not; each turn polls the session ({@link Session#cycle}). A
 * watch face in ambient draws once a minute, and the turns were most of the simulator's CPU while
 * it showed one. A command still runs at once: its reader posts to the main looper, which wakes
 * the loop whatever the frame interval.
 */
final class DozeFrames {
  static final String PROPERTY = "composeai.simulator.dozeFrameMs";

  /** The interval before the doze, while dozing; null while awake. */
  private static Duration awake;

  /**
   * How long frames stay at their rate after the screen dozes: the change to ambient takes a few
   * frames to reach the screen (an androidx face draws its ambient frame off the main thread and
   * posts it), and at a frame a second it took three seconds to show.
   */
  static final long GRACE_MS = 2_000;

  /** Counts the dozes, so a slow-down posted for one that has since woken is dropped. */
  private static int generation;

  private DozeFrames() {}

  /** The screen went to [dozing] (ambient or off) or back on. On the main thread. */
  static void screen(boolean dozing) {
    long ms = intervalMs();
    if (ms <= 0) return;
    if (dozing) {
      if (awake != null) return;
      awake = ShadowChoreographer.getFrameDelay();
      int doze = ++generation;
      new android.os.Handler(android.os.Looper.getMainLooper())
          .postDelayed(
              () -> {
                if (doze == generation && awake != null) {
                  ShadowChoreographer.setFrameDelay(Duration.ofMillis(ms));
                }
              },
              GRACE_MS);
    } else if (awake != null) {
      generation++;
      ShadowChoreographer.setFrameDelay(awake);
      awake = null;
    }
  }

  /** Whether frames are slowed now. */
  static boolean dozing() {
    return awake != null;
  }

  static long intervalMs() {
    String value = System.getProperty(PROPERTY);
    if (value == null || value.isBlank()) return 0;
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      return 0;
    }
  }
}
