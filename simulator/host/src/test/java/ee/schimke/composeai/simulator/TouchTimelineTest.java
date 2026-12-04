package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class TouchTimelineTest {

  @Test
  public void samplesKeepTheClientsSpacingThoughTheyArriveTogether() {
    TouchTimeline timeline = new TouchTimeline();
    assertEquals(1_000, timeline.down(1_000, 5_000.0));
    // Three moves 16 ms apart, queued behind a slow cycle, arrive 80 ms after the down.
    assertArrayEquals(
        new long[] {1_016, 1_032, 1_048},
        timeline.place(1_080, new double[] {5_016.0, 5_032.0, 5_048.0}));
    // The lift, 8 ms after the last move, arrives in the next cycle, 70 ms later.
    assertArrayEquals(new long[] {1_056}, timeline.place(1_150, new double[] {5_056.0}));
  }

  @Test
  public void noSampleIsPlacedAfterNow() {
    TouchTimeline timeline = new TouchTimeline();
    timeline.down(1_000, 5_000.0);
    // The client is 30 ms ahead of what has passed here: the newest sample is now.
    assertArrayEquals(
        new long[] {1_004, 1_020}, timeline.place(1_020, new double[] {5_034.0, 5_050.0}));
    // Later samples keep their spacing from the slid anchor.
    assertArrayEquals(new long[] {1_036}, timeline.place(1_100, new double[] {5_066.0}));
  }

  @Test
  public void timesNeverGoBackwards() {
    TouchTimeline timeline = new TouchTimeline();
    timeline.down(1_000, 5_000.0);
    timeline.place(1_050, new double[] {5_040.0});
    assertArrayEquals(new long[] {1_040}, timeline.place(1_060, new double[] {5_020.0}));
  }

  @Test
  public void anUntimedPointerIsStampedOnArrival() {
    TouchTimeline timeline = new TouchTimeline();
    timeline.down(1_000, Double.NaN);
    assertArrayEquals(new long[] {1_080}, timeline.place(1_080, new double[] {5_016.0}));
    TouchTimeline timed = new TouchTimeline();
    timed.down(1_000, 5_000.0);
    assertArrayEquals(new long[] {1_080}, timed.place(1_080, new double[] {Double.NaN}));
  }
}
