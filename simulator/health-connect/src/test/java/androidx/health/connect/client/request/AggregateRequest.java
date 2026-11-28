package androidx.health.connect.client.request;

import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.metadata.DataOrigin;
import androidx.health.connect.client.time.TimeRangeFilter;
import java.util.Collections;
import java.util.Set;

/** Test mirror of Jetpack {@code AggregateRequest}. */
public final class AggregateRequest {
  private final Set<AggregateMetric<?>> metrics;
  private final TimeRangeFilter timeRangeFilter;
  private final Set<DataOrigin> dataOriginFilter;

  public AggregateRequest(Set<AggregateMetric<?>> metrics, TimeRangeFilter timeRangeFilter) {
    this(metrics, timeRangeFilter, Collections.emptySet());
  }

  public AggregateRequest(
      Set<AggregateMetric<?>> metrics,
      TimeRangeFilter timeRangeFilter,
      Set<DataOrigin> dataOriginFilter) {
    this.metrics = metrics;
    this.timeRangeFilter = timeRangeFilter;
    this.dataOriginFilter = dataOriginFilter;
  }

  public Set<AggregateMetric<?>> getMetrics() {
    return metrics;
  }

  public TimeRangeFilter getTimeRangeFilter() {
    return timeRangeFilter;
  }

  public Set<DataOrigin> getDataOriginFilter() {
    return dataOriginFilter;
  }
}
