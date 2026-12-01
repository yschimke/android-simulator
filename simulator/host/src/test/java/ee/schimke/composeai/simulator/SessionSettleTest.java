package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Regression tests for #218 (item 3): Wear {@code back} settles longer than phone by default. */
public class SessionSettleTest {

  @Test
  public void wearBackUsesLongerDefaultSettle() {
    assertEquals(
        SessionSettle.DEFAULT_WEAR_BACK_MS, SessionSettle.defaultMs("back", true, true));
    assertEquals(SessionSettle.DEFAULT_MS, SessionSettle.defaultMs("back", true, false));
    assertEquals(SessionSettle.DEFAULT_MS, SessionSettle.defaultMs("tap", true, true));
    assertEquals(0L, SessionSettle.defaultMs("info", false, true));
  }
}
