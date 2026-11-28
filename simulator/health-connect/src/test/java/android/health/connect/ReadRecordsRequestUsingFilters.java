package android.health.connect;

import android.health.connect.datatypes.DataOrigin;
import android.health.connect.datatypes.Record;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Test mirror of platform {@code ReadRecordsRequestUsingFilters}. */
public final class ReadRecordsRequestUsingFilters<T extends Record> extends ReadRecordsRequest<T> {
  private final TimeRangeFilter timeRangeFilter;
  private final Set<DataOrigin> dataOrigins;
  private final boolean ascending;
  private final int pageSize;
  private final long pageToken;

  ReadRecordsRequestUsingFilters(
      Class<T> recordType,
      TimeRangeFilter timeRangeFilter,
      Set<DataOrigin> dataOrigins,
      boolean ascending,
      int pageSize,
      long pageToken) {
    super(recordType);
    this.timeRangeFilter = timeRangeFilter;
    this.dataOrigins = Collections.unmodifiableSet(new LinkedHashSet<>(dataOrigins));
    this.ascending = ascending;
    this.pageSize = pageSize;
    this.pageToken = pageToken;
  }

  public TimeRangeFilter getTimeRangeFilter() {
    return timeRangeFilter;
  }

  public Set<DataOrigin> getDataOrigins() {
    return dataOrigins;
  }

  public boolean isAscending() {
    return ascending;
  }

  public int getPageSize() {
    return pageSize;
  }

  public long getPageToken() {
    return pageToken;
  }

  public static final class Builder<T extends Record> {
    private final Class<T> recordType;
    private TimeRangeFilter timeRangeFilter;
    private final Set<DataOrigin> dataOrigins = new LinkedHashSet<>();
    private boolean ascending = true;
    private int pageSize = 1000;
    private long pageToken = -1L;

    public Builder(Class<T> recordType) {
      this.recordType = recordType;
    }

    public Builder<T> setTimeRangeFilter(TimeRangeFilter timeRangeFilter) {
      this.timeRangeFilter = timeRangeFilter;
      return this;
    }

    public Builder<T> addDataOrigins(DataOrigin dataOrigin) {
      this.dataOrigins.add(dataOrigin);
      return this;
    }

    public Builder<T> setAscending(boolean ascending) {
      this.ascending = ascending;
      return this;
    }

    public Builder<T> setPageSize(int pageSize) {
      this.pageSize = pageSize;
      return this;
    }

    public Builder<T> setPageToken(long pageToken) {
      this.pageToken = pageToken;
      return this;
    }

    public ReadRecordsRequestUsingFilters<T> build() {
      return new ReadRecordsRequestUsingFilters<>(
          recordType, timeRangeFilter, dataOrigins, ascending, pageSize, pageToken);
    }
  }
}
