package android.health.connect;

import java.time.Instant;

/** Test mirror of platform {@code TimeInstantRangeFilter}. */
public final class TimeInstantRangeFilter implements TimeRangeFilter {
  private final Instant startTime;
  private final Instant endTime;

  TimeInstantRangeFilter(Instant startTime, Instant endTime) {
    this.startTime = startTime;
    this.endTime = endTime;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public boolean isBounded() {
    return startTime != null && endTime != null;
  }

  public static final class Builder {
    private Instant startTime;
    private Instant endTime;

    public Builder setStartTime(Instant startTime) {
      this.startTime = startTime;
      return this;
    }

    public Builder setEndTime(Instant endTime) {
      this.endTime = endTime;
      return this;
    }

    public TimeInstantRangeFilter build() {
      return new TimeInstantRangeFilter(startTime, endTime);
    }
  }
}
