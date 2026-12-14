package ee.schimke.composeai.simulator;

import android.app.UiAutomation;
import android.os.Looper;
import java.time.Duration;
import javax.annotation.Priority;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.simulator.pluginapi.RemoteControl;

/**
 * Robolectric's simulator plugin hook, ranked above its no-op default. The simulator calls {@link
 * #connect} once the launcher activity has been requested and {@link #onCycle} on every turn of its
 * main loop, always on the sandbox's main thread; both hand off to {@link Session}.
 *
 * <p>Always active, control channel or not: without {@link Navigator}'s pump an app could not get
 * past its first screen, since Robolectric records {@code startActivity} instead of acting on it.
 */
@Priority(100)
public final class SimulatorControl implements RemoteControl {

  private Session session;

  public SimulatorControl() {}

  @Override
  public void connect(UiAutomation uiAutomation, Looper looper) {
    session = new Session(RuntimeEnvironment.getApplication(), uiAutomation, Protocol.create());
    session.start();
    // `--instrument`: the test APK's tests, on a thread of their own while this one loops.
    if (InstrumentationRun.enabled()) InstrumentationRun.start(RuntimeEnvironment.getApplication());
  }

  @Override
  public void onCycle(long uptimeNanos) {
    clock.keepUp(uptimeNanos);
    if (session != null) session.cycle();
  }

  private final WallClock clock = new WallClock();

  /**
   * Keeps the simulated clock up with real time, and no further. Robolectric's simulator loop moves
   * the clock by the real time each turn takes (its wait for the next task, then the tasks it ran and
   * this hook); a loop that only counted its waits fell behind while a busy main thread ran tasks
   * and drew, three to four times slower while a Compose UI animated. Every other thread measures
   * real time (an instrumentation test's waits, a UiAutomator long press, an app's I/O against its
   * own timeout) while the app's timers ({@code postDelayed}, a {@code withTimeout} on the main
   * dispatcher) run on the simulated clock, so the two have to agree.
   *
   * <p>The catch-up counts what the clock is behind since it started, not per turn: a turn longer
   * than the last one is behind by its difference, but Robolectric's loop makes that up itself once
   * the turn ends. Counting each turn on its own added it twice, and a main thread whose frames took
   * 0 and 40 ms in turn ran the clock 1.6 times as fast as real time, so a 1 s timeout around 0.9 s
   * of real I/O expired first. A clock already ahead (a {@code SystemClock.sleep} on the main
   * thread, a {@code clock advance}) is left as it is, and counts as level again once it is more
   * than {@link #MAX_AHEAD_NANOS} ahead, so a jump forward does not stop the catch-up for as long.
   */
  static final class WallClock {
    /** How far ahead of real time the clock may run before a lag is made up again. */
    static final long MAX_AHEAD_NANOS = 250_000_000L;

    private final java.util.function.LongSupplier wallNanos;
    private final java.util.function.LongConsumer advance;
    private boolean started;
    private long lastWall;
    private long lastUptime;

    /** Real time less simulated time since the start: positive behind, negative ahead. */
    private long behind;

    WallClock() {
      this(
          System::nanoTime,
          nanos -> org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofNanos(nanos)));
    }

    WallClock(java.util.function.LongSupplier wallNanos, java.util.function.LongConsumer advance) {
      this.wallNanos = wallNanos;
      this.advance = advance;
    }

    void keepUp(long uptimeNanos) {
      long wall = wallNanos.getAsLong();
      if (started) {
        behind += (wall - lastWall) - (uptimeNanos - lastUptime);
        if (behind > 0) {
          advance.accept(behind);
          uptimeNanos += behind;
          behind = 0;
        } else if (behind < -MAX_AHEAD_NANOS) {
          behind = -MAX_AHEAD_NANOS;
        }
      }
      started = true;
      lastWall = wall;
      lastUptime = uptimeNanos;
    }
  }

  @Override
  public void disconnect(Duration timeout) {
    Session s = session;
    session = null;
    if (s != null) s.shutdown();
  }
}
