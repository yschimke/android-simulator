package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class WallClockTest {

  @Test
  public void aCycleThatRanLongerThanTheClockMovedIsMadeUp() {
    long[] wall = {1_000};
    List<Long> advanced = new ArrayList<>();
    SimulatorControl.WallClock clock =
        new SimulatorControl.WallClock(() -> wall[0], advanced::add);

    clock.keepUp(5_000);
    // 300 ns of real time, the simulated clock moved 100: 200 behind.
    wall[0] += 300;
    clock.keepUp(5_100);
    assertEquals(List.of(200L), advanced);

    // Next cycle measures from where the catch-up left it (5_300), not where the loop said.
    wall[0] += 50;
    clock.keepUp(5_350);
    assertEquals(List.of(200L), advanced);
  }

  @Test
  public void aClockAheadOfRealTimeIsLeftAlone() {
    long[] wall = {0};
    List<Long> advanced = new ArrayList<>();
    SimulatorControl.WallClock clock =
        new SimulatorControl.WallClock(() -> wall[0], advanced::add);

    clock.keepUp(0);
    // A main-thread SystemClock.sleep(…) jumped it 1 000 ahead in 10 of real time.
    wall[0] += 10;
    clock.keepUp(1_000);
    assertEquals(List.of(), advanced);
  }

  @Test
  public void aLongTurnThatTheLoopMadeUpIsNotAddedAgain() {
    // Robolectric's loop: it waits for the next task (and moves the clock by that wait), runs the
    // due tasks, calls keepUp, then moves the clock by the time the tasks and the hook took.
    long[] wall = {0};
    long[] uptime = {0};
    SimulatorControl.WallClock clock =
        new SimulatorControl.WallClock(() -> wall[0], nanos -> uptime[0] += nanos);
    long frame = 16_000_000L;
    for (int turn = 0; turn < 200; turn++) {
      wall[0] += frame;
      uptime[0] += frame;
      long tasks = turn % 2 == 0 ? 40_000_000L : 0;
      long start = wall[0];
      wall[0] += tasks;
      clock.keepUp(uptime[0]);
      wall[0] += 1_000_000L;
      uptime[0] += wall[0] - start;
    }
    // Level with real time, not 1.6 times as fast (it gained 40 ms every other turn).
    assertEquals(0, (uptime[0] - wall[0]) / 1_000_000L);
  }

  @Test
  public void aClockFarAheadCatchesUpAgainAfterTheLimit() {
    long[] wall = {0};
    List<Long> advanced = new ArrayList<>();
    SimulatorControl.WallClock clock =
        new SimulatorControl.WallClock(() -> wall[0], advanced::add);

    clock.keepUp(0);
    // `clock advance` by a day: far ahead, held at the limit.
    long day = 86_400_000_000_000L;
    wall[0] += 10;
    clock.keepUp(day);
    assertEquals(List.of(), advanced);
    // A turn whose time the loop did not count, longer than the limit: the rest is made up.
    wall[0] += SimulatorControl.WallClock.MAX_AHEAD_NANOS + 100;
    clock.keepUp(day);
    assertEquals(List.of(100L), advanced);
  }
}
