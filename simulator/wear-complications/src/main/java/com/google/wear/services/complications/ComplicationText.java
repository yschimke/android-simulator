package com.google.wear.services.complications;

/**
 * Text in a complication: plain, dynamic, or relative to the time it is shown. The simulator's
 * copy keeps what the app set and gives a readable summary for the {@code wearComplications}
 * command; the watch face draws the data its source returns when the host asks it again.
 */
public abstract class ComplicationText {

  ComplicationText() {}

  /** What the text shows, or describes when it depends on the time it is drawn. */
  public abstract String summary();

  @Override
  public String toString() {
    return summary();
  }
}
