package android.health.connect.datatypes;

import android.health.connect.datatypes.units.Length;
import java.time.Instant;

/** Test mirror of platform {@code DistanceRecord}. */
public final class DistanceRecord extends Record {
  private final Instant startTime;
  private final Instant endTime;
  private final Length distance;

  DistanceRecord(Metadata metadata, Instant startTime, Instant endTime, Length distance) {
    super(metadata);
    this.startTime = startTime;
    this.endTime = endTime;
    this.distance = distance;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public Length getDistance() {
    return distance;
  }

  public static final class Builder {
    private final Metadata metadata;
    private final Instant startTime;
    private final Instant endTime;
    private final Length distance;

    public Builder(Metadata metadata, Instant startTime, Instant endTime, Length distance) {
      this.metadata = metadata;
      this.startTime = startTime;
      this.endTime = endTime;
      this.distance = distance;
    }

    public DistanceRecord build() {
      return new DistanceRecord(metadata, startTime, endTime, distance);
    }
  }
}
