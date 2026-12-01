package ee.schimke.composeai.simulator;

/**
 * Default settle durations after control-channel commands, before replying to the client.
 *
 * <p>Wear's {@code SwipeDismissableNavHost} dismiss transition takes ~400–500 ms, so {@code back}
 * settles longer on Wear unless the caller passes an explicit {@code settleMs}.
 */
final class SessionSettle {

  static final long DEFAULT_MS = 250;
  static final long DEFAULT_WEAR_BACK_MS = 600;

  private SessionSettle() {}

  static long defaultMs(String name, boolean changesUi, boolean wear) {
    if ("back".equals(name) && wear) return DEFAULT_WEAR_BACK_MS;
    return changesUi ? DEFAULT_MS : 0;
  }
}
