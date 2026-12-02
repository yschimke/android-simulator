package com.google.wear.services.complications;

import android.icu.util.TimeZone;

/** Complication text showing the time in a format, such as "HH:mm" in another time zone. */
public final class TimeFormatComplicationText extends ComplicationText {

  private final String format;
  private final int style;
  private final CharSequence surroundingText;
  private final TimeZone timeZone;

  private TimeFormatComplicationText(Builder b) {
    this.format = b.format;
    this.style = b.style;
    this.surroundingText = b.surroundingText;
    this.timeZone = b.timeZone;
  }

  public String getFormat() {
    return format;
  }

  public int getStyle() {
    return style;
  }

  public CharSequence getSurroundingText() {
    return surroundingText;
  }

  public TimeZone getTimeZone() {
    return timeZone;
  }

  @Override
  public String summary() {
    String time = "(time " + format + ")";
    return surroundingText == null ? time : surroundingText + " " + time;
  }

  /** Builds a {@link TimeFormatComplicationText}. */
  public static final class Builder {
    private String format;
    private int style;
    private CharSequence surroundingText;
    private TimeZone timeZone;

    public Builder() {}

    public Builder setFormat(String format) {
      this.format = format;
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

    public Builder setTimeZone(TimeZone timeZone) {
      this.timeZone = timeZone;
      return this;
    }

    public TimeFormatComplicationText build() {
      return new TimeFormatComplicationText(this);
    }
  }
}
