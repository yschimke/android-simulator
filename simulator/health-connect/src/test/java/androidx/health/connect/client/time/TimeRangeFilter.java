package androidx.health.connect.client.time;

import java.time.Instant;

/** Test mirror of Jetpack {@code TimeRangeFilter}. */
public final class TimeRangeFilter {
  private final Instant startTime;
  private final Instant endTime;

  private TimeRangeFilter(Instant startTime, Instant endTime) {
    this.startTime = startTime;
    this.endTime = endTime;
  }

  public static TimeRangeFilter between(Instant startTime, Instant endTime) {
    return new TimeRangeFilter(startTime, endTime);
  }

  public static TimeRangeFilter after(Instant startTime) {
    return new TimeRangeFilter(startTime, null);
  }

  public static TimeRangeFilter before(Instant endTime) {
    return new TimeRangeFilter(null, endTime);
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }
}
