package android.health.connect.datatypes;

import android.health.connect.datatypes.units.Energy;
import java.time.Instant;

/** Test mirror of platform {@code ActiveCaloriesBurnedRecord}. */
public final class ActiveCaloriesBurnedRecord extends Record {
  private final Instant startTime;
  private final Instant endTime;
  private final Energy energy;

  ActiveCaloriesBurnedRecord(Metadata metadata, Instant startTime, Instant endTime, Energy energy) {
    super(metadata);
    this.startTime = startTime;
    this.endTime = endTime;
    this.energy = energy;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public Energy getEnergy() {
    return energy;
  }

  public static final class Builder {
    private final Metadata metadata;
    private final Instant startTime;
    private final Instant endTime;
    private final Energy energy;

    public Builder(Metadata metadata, Instant startTime, Instant endTime, Energy energy) {
      this.metadata = metadata;
      this.startTime = startTime;
      this.endTime = endTime;
      this.energy = energy;
    }

    public ActiveCaloriesBurnedRecord build() {
      return new ActiveCaloriesBurnedRecord(metadata, startTime, endTime, energy);
    }
  }
}
