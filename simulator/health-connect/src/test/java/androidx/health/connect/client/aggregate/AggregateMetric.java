package androidx.health.connect.client.aggregate;

import java.time.Duration;
import java.util.function.DoubleFunction;
import java.util.function.LongFunction;

/** Test mirror of Jetpack {@code AggregateMetric}. */
public final class AggregateMetric<T> {
  private final String metricKey;
  private final boolean isDouble;
  private final LongFunction<T> longConverter;
  private final DoubleFunction<T> doubleConverter;

  private AggregateMetric(
      String metricKey,
      boolean isDouble,
      LongFunction<T> longConverter,
      DoubleFunction<T> doubleConverter) {
    this.metricKey = metricKey;
    this.isDouble = isDouble;
    this.longConverter = longConverter;
    this.doubleConverter = doubleConverter;
  }

  public static AggregateMetric<Long> longMetric(String key) {
    return new AggregateMetric<>(key, false, Long::valueOf, null);
  }

  public static AggregateMetric<Duration> durationMetric(String key) {
    return new AggregateMetric<>(key, false, Duration::ofMillis, null);
  }

  public static <T> AggregateMetric<T> doubleMetric(String key, DoubleFunction<T> converter) {
    return new AggregateMetric<>(key, true, null, converter);
  }

  public String getMetricKey() {
    return metricKey;
  }

  boolean isDouble() {
    return isDouble;
  }

  T convertLong(long value) {
    return longConverter.apply(value);
  }

  T convertDouble(double value) {
    return doubleConverter.apply(value);
  }
}
