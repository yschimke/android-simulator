package androidx.health.connect.client.records;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.Metadata;
import androidx.health.connect.client.units.Mass;
import java.time.Instant;
import java.time.ZoneOffset;

/** Test mirror of Jetpack {@code WeightRecord}. */
public final class WeightRecord implements Record {
  public static final AggregateMetric<Mass> WEIGHT_AVG =
      AggregateMetric.doubleMetric("Weight_avg_weight", Mass::kilograms);
  public static final AggregateMetric<Mass> WEIGHT_MIN =
      AggregateMetric.doubleMetric("Weight_min_weight", Mass::kilograms);
  public static final AggregateMetric<Mass> WEIGHT_MAX =
      AggregateMetric.doubleMetric("Weight_max_weight", Mass::kilograms);

  private final Instant time;
  private final Mass weight;
  private final Metadata metadata;

  public WeightRecord(Instant time, ZoneOffset zoneOffset, Mass weight, Metadata metadata) {
    this.time = time;
    this.weight = weight;
    this.metadata = metadata == null ? Metadata.EMPTY : metadata;
  }

  public Instant getTime() {
    return time;
  }

  public Mass getWeight() {
    return weight;
  }

  @Override
  public Metadata getMetadata() {
    return metadata;
  }
}
