package android.health.connect.datatypes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Test mirror of platform {@code HeartRateRecord}. */
public final class HeartRateRecord extends Record {
  private final Instant startTime;
  private final Instant endTime;
  private final List<HeartRateSample> samples;

  HeartRateRecord(
      Metadata metadata, Instant startTime, Instant endTime, List<HeartRateSample> samples) {
    super(metadata);
    this.startTime = startTime;
    this.endTime = endTime;
    this.samples = Collections.unmodifiableList(new ArrayList<>(samples));
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public List<HeartRateSample> getSamples() {
    return samples;
  }

  public static final class HeartRateSample {
    private final long beatsPerMinute;
    private final Instant time;

    public HeartRateSample(long beatsPerMinute, Instant time) {
      this.beatsPerMinute = beatsPerMinute;
      this.time = time;
    }

    public long getBeatsPerMinute() {
      return beatsPerMinute;
    }

    public Instant getTime() {
      return time;
    }
  }

  public static final class Builder {
    private final Metadata metadata;
    private final Instant startTime;
    private final Instant endTime;
    private final List<HeartRateSample> samples;

    public Builder(
        Metadata metadata, Instant startTime, Instant endTime, List<HeartRateSample> samples) {
      this.metadata = metadata;
      this.startTime = startTime;
      this.endTime = endTime;
      this.samples = samples;
    }

    public HeartRateRecord build() {
      return new HeartRateRecord(metadata, startTime, endTime, samples);
    }
  }
}
