package androidx.health.connect.client.records;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.Metadata;
import androidx.health.connect.client.units.Length;
import java.time.Instant;
import java.time.ZoneOffset;

/** Test mirror of Jetpack {@code DistanceRecord}. */
public final class DistanceRecord implements Record {
  public static final AggregateMetric<Length> DISTANCE_TOTAL =
      AggregateMetric.doubleMetric("Distance_total_distance", Length::meters);

  private final Instant startTime;
  private final Instant endTime;
  private final Length distance;
  private final Metadata metadata;

  public DistanceRecord(
      Instant startTime,
      ZoneOffset startZoneOffset,
      Instant endTime,
      ZoneOffset endZoneOffset,
      Length distance,
      Metadata metadata) {
    this.startTime = startTime;
    this.endTime = endTime;
    this.distance = distance;
    this.metadata = metadata == null ? Metadata.EMPTY : metadata;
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

  @Override
  public Metadata getMetadata() {
    return metadata;
  }
}
