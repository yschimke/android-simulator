package androidx.health.connect.client.records;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.Metadata;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

/** Test mirror of Jetpack {@code SleepSessionRecord}. */
public final class SleepSessionRecord implements Record {
  public static final AggregateMetric<Duration> SLEEP_DURATION_TOTAL =
      AggregateMetric.durationMetric("SleepSession_total_duration");

  private final Instant startTime;
  private final Instant endTime;
  private final String title;
  private final String notes;
  private final List<?> stages;
  private final Metadata metadata;

  public SleepSessionRecord(
      Instant startTime,
      ZoneOffset startZoneOffset,
      Instant endTime,
      ZoneOffset endZoneOffset,
      String title,
      String notes,
      List<?> stages,
      Metadata metadata) {
    this.startTime = startTime;
    this.endTime = endTime;
    this.title = title;
    this.notes = notes;
    this.stages = stages;
    this.metadata = metadata == null ? Metadata.EMPTY : metadata;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public String getTitle() {
    return title;
  }

  public String getNotes() {
    return notes;
  }

  public List<?> getStages() {
    return stages;
  }

  @Override
  public Metadata getMetadata() {
    return metadata;
  }
}
