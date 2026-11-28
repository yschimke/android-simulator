package androidx.health.connect.client.records;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.Metadata;
import java.time.Instant;
import java.time.ZoneOffset;

/** Test mirror of Jetpack {@code StepsRecord}. */
public final class StepsRecord implements Record {
  public static final AggregateMetric<Long> COUNT_TOTAL =
      AggregateMetric.longMetric("Steps_total_count");

  private final Instant startTime;
  private final ZoneOffset startZoneOffset;
  private final Instant endTime;
  private final ZoneOffset endZoneOffset;
  private final long count;
  private final Metadata metadata;

  public StepsRecord(
      Instant startTime,
      ZoneOffset startZoneOffset,
      Instant endTime,
      ZoneOffset endZoneOffset,
      long count,
      Metadata metadata) {
    this.startTime = startTime;
    this.startZoneOffset = startZoneOffset;
    this.endTime = endTime;
    this.endZoneOffset = endZoneOffset;
    this.count = count;
    this.metadata = metadata == null ? Metadata.EMPTY : metadata;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public ZoneOffset getStartZoneOffset() {
    return startZoneOffset;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public ZoneOffset getEndZoneOffset() {
    return endZoneOffset;
  }

  public long getCount() {
    return count;
  }

  @Override
  public Metadata getMetadata() {
    return metadata;
  }
}
