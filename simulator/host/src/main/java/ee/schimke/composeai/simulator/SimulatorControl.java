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
   * the clock by the real time each turn takes: its wait for the next task, then (after this hook)
   * the tasks it ran and the hook itself. A loop that counted only its waits fell behind while a busy
   * main thread ran tasks and drew, three to four times slower while a Compose UI animated. Every
   * other thread measures real time (an instrumentation test's waits, a UiAutomator long press, an
   * app's I/O against its own timeout) while the app's timers ({@code postDelayed}, a {@code
   * withTimeout} on the main dispatcher) run on the simulated clock, so the two have to agree.
   *
   * <p>This hook runs after the turn's tasks and before the loop counts them, so a turn always looks
   * behind here by the time its tasks took, a lag the loop then makes up itself. Making that up here
   * as well counted it twice: the first composition of a new screen (0.9 s) moved the clock 0.9 s
   * ahead of real time, and a main thread whose frames took 0 and 40 ms in turn ran it 1.6 times as
   * fast, so a 1 s timeout around 0.9 s of real I/O expired first. A lag is made up only as far as
   * it lasted for {@link #WINDOW_NANOS} of real time and {@link #WINDOW_TURNS} turns, every turn
   * in that time behind by at least that much: time the loop misses only grows, while a turn's own
   * tasks are behind for that turn alone.
   * A clock ahead of real time (a {@code SystemClock.sleep} on the main thread, a {@code clock
   * advance}) is left as it is, and counts as at most {@link #MAX_AHEAD_NANOS} ahead, so a jump
   * forward does not stop the catch-up for as long as the jump.
   */
  static final class WallClock {
    /** How long a lag must last before it is made up, in real time and in turns. */
    static final long WINDOW_NANOS = 500_000_000L;

    static final int WINDOW_TURNS = 10;

    /** How far ahead of real time the clock counts as running, at most. */
    static final long MAX_AHEAD_NANOS = 250_000_000L;

    private final java.util.function.LongSupplier wallNanos;
    private final java.util.function.LongConsumer advance;
    private boolean started;
    private long startWall;
    private long lastWall;
    private long lastUptime;

    /** Real time less simulated time at the last turn: positive behind, negative ahead. */
    private long lag;

    /** Each turn's real time and lag, within the window, oldest first. */
    private final java.util.ArrayDeque<long[]> recent = new java.util.ArrayDeque<>();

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
      if (!started) {
        started = true;
        startWall = wall;
      } else {
        lag = Math.max(-MAX_AHEAD_NANOS, lag + (wall - lastWall) - (uptimeNanos - lastUptime));
      }
      lastWall = wall;
      lastUptime = uptimeNanos;
      recent.addLast(new long[] {wall, lag});
      while (recent.size() > WINDOW_TURNS && wall - recent.peekFirst()[0] > WINDOW_NANOS) {
        recent.pollFirst();
      }
      if (wall - startWall < WINDOW_NANOS || recent.size() < WINDOW_TURNS) return;
      long behind = Long.MAX_VALUE;
      for (long[] turn : recent) behind = Math.min(behind, turn[1]);
      if (behind <= 0) return;
      advance.accept(behind);
      lastUptime += behind;
      lag -= behind;
      for (long[] turn : recent) turn[1] -= behind;
    }
  }

  @Override
  public void disconnect(Duration timeout) {
    Session s = session;
    session = null;
    if (s != null) s.shutdown();
  }
}
