package androidx.health.connect.client.records;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.Metadata;
import androidx.health.connect.client.units.Energy;
import java.time.Instant;
import java.time.ZoneOffset;

/** Test mirror of Jetpack {@code ActiveCaloriesBurnedRecord}. */
public final class ActiveCaloriesBurnedRecord implements Record {
  public static final AggregateMetric<Energy> ACTIVE_CALORIES_TOTAL =
      AggregateMetric.doubleMetric("ActiveCaloriesBurned_total_energy", Energy::kilocalories);

  private final Instant startTime;
  private final Instant endTime;
  private final Energy energy;
  private final Metadata metadata;

  public ActiveCaloriesBurnedRecord(
      Instant startTime,
      ZoneOffset startZoneOffset,
      Instant endTime,
      ZoneOffset endZoneOffset,
      Energy energy,
      Metadata metadata) {
    this.startTime = startTime;
    this.endTime = endTime;
    this.energy = energy;
    this.metadata = metadata == null ? Metadata.EMPTY : metadata;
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

  @Override
  public Metadata getMetadata() {
    return metadata;
  }
}
