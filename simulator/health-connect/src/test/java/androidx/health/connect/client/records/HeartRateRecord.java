package androidx.health.connect.client.records;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.Metadata;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

/** Test mirror of Jetpack {@code HeartRateRecord}. */
public final class HeartRateRecord implements Record {
  public static final AggregateMetric<Long> BPM_AVG =
      AggregateMetric.longMetric("HeartRate_avg_bpm");
  public static final AggregateMetric<Long> BPM_MIN =
      AggregateMetric.longMetric("HeartRate_min_bpm");
  public static final AggregateMetric<Long> BPM_MAX =
      AggregateMetric.longMetric("HeartRate_max_bpm");
  public static final AggregateMetric<Long> MEASUREMENTS_COUNT =
      AggregateMetric.longMetric("HeartRate_count_measurements");

  public static final class Sample {
    private final Instant time;
    private final long beatsPerMinute;

    public Sample(Instant time, long beatsPerMinute) {
      this.time = time;
      this.beatsPerMinute = beatsPerMinute;
    }

    public Instant getTime() {
      return time;
    }

    public long getBeatsPerMinute() {
      return beatsPerMinute;
    }
  }

  private final Instant startTime;
  private final ZoneOffset startZoneOffset;
  private final Instant endTime;
  private final ZoneOffset endZoneOffset;
  private final List<Sample> samples;
  private final Metadata metadata;

  public HeartRateRecord(
      Instant startTime,
      ZoneOffset startZoneOffset,
      Instant endTime,
      ZoneOffset endZoneOffset,
      List<Sample> samples,
      Metadata metadata) {
    this.startTime = startTime;
    this.startZoneOffset = startZoneOffset;
    this.endTime = endTime;
    this.endZoneOffset = endZoneOffset;
    this.samples = samples;
    this.metadata = metadata == null ? Metadata.EMPTY : metadata;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public List<Sample> getSamples() {
    return samples;
  }

  @Override
  public Metadata getMetadata() {
    return metadata;
  }
}
