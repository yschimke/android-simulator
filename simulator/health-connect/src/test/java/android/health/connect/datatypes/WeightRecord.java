package android.health.connect.datatypes;

import android.health.connect.datatypes.units.Mass;
import java.time.Instant;

/** Test mirror of platform {@code WeightRecord}. */
public final class WeightRecord extends Record {
  private final Instant time;
  private final Mass weight;

  WeightRecord(Metadata metadata, Instant time, Mass weight) {
    super(metadata);
    this.time = time;
    this.weight = weight;
  }

  public Instant getTime() {
    return time;
  }

  public Mass getWeight() {
    return weight;
  }

  public static final class Builder {
    private final Metadata metadata;
    private final Instant time;
    private final Mass weight;

    public Builder(Metadata metadata, Instant time, Mass weight) {
      this.metadata = metadata;
      this.time = time;
      this.weight = weight;
    }

    public WeightRecord build() {
      return new WeightRecord(metadata, time, weight);
    }
  }
}
