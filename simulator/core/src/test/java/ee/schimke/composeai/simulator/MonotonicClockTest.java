package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class MonotonicClockTest {

  @Test
  public void catchesUpToTheHostsClock() {
    // Robolectric's 100 ms against a host up for 45 minutes.
    assertEquals(2_699_900_000_000L, MonotonicClock.catchUpNanos(2_700_000_000_000L, 100_000_000L));
  }

  @Test
  public void neverMovesBack() {
    assertEquals(0L, MonotonicClock.catchUpNanos(5_000L, 5_000L));
    assertEquals(0L, MonotonicClock.catchUpNanos(5_000L, 6_000L));
  }
}
