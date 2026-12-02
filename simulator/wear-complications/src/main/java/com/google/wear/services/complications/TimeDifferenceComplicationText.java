package com.google.wear.services.complications;

import java.util.concurrent.TimeUnit;

/** Complication text counting to or from a reference period, such as "5 min" before an event. */
public final class TimeDifferenceComplicationText extends ComplicationText {

  private final long referencePeriodStartMillis;
  private final long referencePeriodEndMillis;
  private final int style;
  private final CharSequence surroundingText;
  private final boolean showNowText;
  private final TimeUnit minimumUnit;

  private TimeDifferenceComplicationText(Builder b) {
    this.referencePeriodStartMillis = b.referencePeriodStartMillis;
    this.referencePeriodEndMillis = b.referencePeriodEndMillis;
    this.style = b.style;
    this.surroundingText = b.surroundingText;
    this.showNowText = b.showNowText;
    this.minimumUnit = b.minimumUnit;
  }

  public long getReferencePeriodStartMillis() {
    return referencePeriodStartMillis;
  }

  public long getReferencePeriodEndMillis() {
    return referencePeriodEndMillis;
  }

  public int getStyle() {
    return style;
  }

  public CharSequence getSurroundingText() {
    return surroundingText;
  }

  public boolean getShowNowText() {
    return showNowText;
  }

  public TimeUnit getMinimumUnit() {
    return minimumUnit;
  }

  @Override
  public String summary() {
    String period =
        "(time difference " + referencePeriodStartMillis + ".." + referencePeriodEndMillis + ")";
    return surroundingText == null ? period : surroundingText + " " + period;
  }

  /** Builds a {@link TimeDifferenceComplicationText}. */
  public static final class Builder {
    private long referencePeriodStartMillis;
    private long referencePeriodEndMillis = Long.MAX_VALUE;
    private int style;
    private CharSequence surroundingText;
    private boolean showNowText = true;
    private TimeUnit minimumUnit;

    public Builder() {}

    public Builder setReferencePeriodStartMillis(long millis) {
      this.referencePeriodStartMillis = millis;
      return this;
    }

    public Builder setReferencePeriodEndMillis(long millis) {
      this.referencePeriodEndMillis = millis;
      return this;
    }

    public Builder setStyle(int style) {
      this.style = style;
      return this;
    }

    public Builder setSurroundingText(CharSequence text) {
      this.surroundingText = text;
      return this;
    }

    public Builder setShowNowText(boolean show) {
      this.showNowText = show;
      return this;
    }

    public Builder setMinimumUnit(TimeUnit unit) {
      this.minimumUnit = unit;
      return this;
    }

    public TimeDifferenceComplicationText build() {
      return new TimeDifferenceComplicationText(this);
    }
  }
}
