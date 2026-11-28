package androidx.health.connect.client.aggregate;

import androidx.health.connect.client.metadata.DataOrigin;
import java.util.Map;
import java.util.Set;

/** Test mirror of Jetpack {@code AggregationResult}. */
public final class AggregationResult {
  private final Map<String, Long> longValues;
  private final Map<String, Double> doubleValues;
  private final Set<DataOrigin> dataOrigins;

  public AggregationResult(
      Map<String, Long> longValues, Map<String, Double> doubleValues, Set<DataOrigin> dataOrigins) {
    this.longValues = longValues;
    this.doubleValues = doubleValues;
    this.dataOrigins = dataOrigins;
  }

  public <T> T get(AggregateMetric<T> metric) {
    String key = metric.getMetricKey();
    if (metric.isDouble()) {
      Double v = doubleValues.get(key);
      return v == null ? null : metric.convertDouble(v);
    } else {
      Long v = longValues.get(key);
      return v == null ? null : metric.convertLong(v);
    }
  }

  public Set<DataOrigin> getDataOrigins() {
    return dataOrigins;
  }
}
