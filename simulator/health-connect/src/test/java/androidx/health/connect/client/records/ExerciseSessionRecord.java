package androidx.health.connect.client.records;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.Metadata;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

/** Test mirror of Jetpack {@code ExerciseSessionRecord}. */
public final class ExerciseSessionRecord implements Record {
  public static final AggregateMetric<Duration> EXERCISE_DURATION_TOTAL =
      AggregateMetric.durationMetric("ExerciseSession_total_duration");

  private final Instant startTime;
  private final Instant endTime;
  private final int exerciseType;
  private final String title;
  private final String notes;
  private final Metadata metadata;

  public ExerciseSessionRecord(
      Instant startTime,
      ZoneOffset startZoneOffset,
      Instant endTime,
      ZoneOffset endZoneOffset,
      int exerciseType,
      String title,
      String notes,
      Metadata metadata) {
    this.startTime = startTime;
    this.endTime = endTime;
    this.exerciseType = exerciseType;
    this.title = title;
    this.notes = notes;
    this.metadata = metadata == null ? Metadata.EMPTY : metadata;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public int getExerciseType() {
    return exerciseType;
  }

  public String getTitle() {
    return title;
  }

  public String getNotes() {
    return notes;
  }

  @Override
  public Metadata getMetadata() {
    return metadata;
  }
}
