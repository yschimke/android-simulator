package android.health.connect.datatypes;

import java.time.Instant;

/** Test mirror of platform {@code StepsRecord}. */
public final class StepsRecord extends Record {
  private final Instant startTime;
  private final Instant endTime;
  private final long count;

  StepsRecord(Metadata metadata, Instant startTime, Instant endTime, long count) {
    super(metadata);
    this.startTime = startTime;
    this.endTime = endTime;
    this.count = count;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public long getCount() {
    return count;
  }

  public static final class Builder {
    private final Metadata metadata;
    private final Instant startTime;
    private final Instant endTime;
    private final long count;

    public Builder(Metadata metadata, Instant startTime, Instant endTime, long count) {
      this.metadata = metadata;
      this.startTime = startTime;
      this.endTime = endTime;
      this.count = count;
    }

    public StepsRecord build() {
      return new StepsRecord(metadata, startTime, endTime, count);
    }
  }
}
