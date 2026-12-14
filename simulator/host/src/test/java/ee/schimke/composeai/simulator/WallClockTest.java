package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WallClockTest {

  private static final long MS = 1_000_000L;
  private static final long FRAME = 16 * MS;

  /**
   * Robolectric's loop: it waits for the next task (and moves the clock by that wait), runs the due
   * tasks, calls keepUp, then moves the clock by the time the tasks and the hook took; unless
   * {@code countsTasks} is false, a loop that moved the clock by its waits alone. Returns how far
   * ahead of real time the clock ended, in ms.
   */
  private static long loop(long[] tasksMs, boolean countsTasks) {
    long[] wall = {0};
    long[] uptime = {0};
    SimulatorControl.WallClock clock =
        new SimulatorControl.WallClock(() -> wall[0], nanos -> uptime[0] += nanos);
    for (long tasks : tasksMs) {
      wall[0] += FRAME;
      uptime[0] += FRAME;
      long start = wall[0];
      wall[0] += tasks * MS;
      clock.keepUp(uptime[0]);
      wall[0] += MS;
      if (countsTasks) uptime[0] += wall[0] - start;
    }
    return (uptime[0] - wall[0]) / MS;
  }

  @Test
  public void turnsThatAlternateLongAndShortKeepTheClockLevel() {
    long[] tasks = new long[200];
    for (int i = 0; i < tasks.length; i += 2) tasks[i] = 40;
    // Level with real time, not 1.6 times as fast (it gained 40 ms every other turn).
    assertEquals(0, loop(tasks, true));
  }

  @Test
  public void longTurnsTheLoopMakesUpAreNotAddedAgain() {
    // A new screen's first composition (900 ms), then two more slow turns, then frames.
    long[] tasks = new long[100];
    tasks[5] = 900;
    tasks[6] = 300;
    tasks[7] = 250;
    assertEquals(0, loop(tasks, true));
  }

  @Test
  public void steadySlowFramesRunAheadByAFrameAtMost() {
    long[] tasks = new long[200];
    java.util.Arrays.fill(tasks, 40);
    long ahead = loop(tasks, true);
    assertTrue("ahead " + ahead, ahead >= 0 && ahead <= 41);
  }

  @Test
  public void aLoopThatMissesTheTasksTimeIsKeptUp() {
    long[] tasks = new long[200];
    java.util.Arrays.fill(tasks, 40);
    // Behind by at most the window's worth, not by 40 ms a turn (8 s).
    long ahead = loop(tasks, false);
    assertTrue("ahead " + ahead, ahead <= 0 && ahead >= -600);
  }

  @Test
  public void aClockAheadOfRealTimeIsLeftAlone() {
    long[] wall = {0};
    long[] uptime = {0};
    SimulatorControl.WallClock clock =
        new SimulatorControl.WallClock(() -> wall[0], nanos -> uptime[0] += nanos);
    clock.keepUp(uptime[0]);
    // A main-thread SystemClock.sleep(…) jumped it 1 s ahead in 10 ms of real time.
    wall[0] += 10 * MS;
    uptime[0] += 1_000 * MS;
    for (int i = 0; i < 50; i++) {
      wall[0] += FRAME;
      uptime[0] += FRAME;
      clock.keepUp(uptime[0]);
    }
    assertEquals(990, (uptime[0] - wall[0]) / MS);
  }

  @Test
  public void aClockFarAheadCatchesUpAgainAfterTheLimit() {
    long[] wall = {0};
    long[] uptime = {0};
    SimulatorControl.WallClock clock =
        new SimulatorControl.WallClock(() -> wall[0], nanos -> uptime[0] += nanos);
    clock.keepUp(uptime[0]);
    // `clock advance` by a day: far ahead, counted as the limit.
    uptime[0] += 86_400_000 * MS;
    wall[0] += MS;
    clock.keepUp(uptime[0]);
    // Then a loop that misses 2 s of real time: past the limit, the rest is made up.
    long before = uptime[0];
    for (int i = 0; i < 100; i++) {
      wall[0] += 20 * MS;
      clock.keepUp(uptime[0]);
    }
    long madeUp = (uptime[0] - before) / MS;
    assertTrue("made up " + madeUp, madeUp >= 2_000 - 250 - 600 && madeUp <= 2_000 - 250);
  }
}
