package androidx.health.connect.client.request;

import androidx.health.connect.client.metadata.DataOrigin;
import androidx.health.connect.client.records.Record;
import androidx.health.connect.client.time.TimeRangeFilter;
import java.util.Collections;
import java.util.Set;

/** Test mirror of Jetpack {@code ReadRecordsRequest}. */
public final class ReadRecordsRequest<T extends Record> {
  private final Class<T> recordType;
  private final TimeRangeFilter timeRangeFilter;
  private final Set<DataOrigin> dataOriginFilter;
  private final boolean ascendingOrder;
  private final int pageSize;
  private final String pageToken;

  public ReadRecordsRequest(Class<T> recordType, TimeRangeFilter timeRangeFilter) {
    this(recordType, timeRangeFilter, Collections.emptySet(), true, 1000, null);
  }

  public ReadRecordsRequest(
      Class<T> recordType,
      TimeRangeFilter timeRangeFilter,
      Set<DataOrigin> dataOriginFilter,
      boolean ascendingOrder,
      int pageSize) {
    this(recordType, timeRangeFilter, dataOriginFilter, ascendingOrder, pageSize, null);
  }

  public ReadRecordsRequest(
      Class<T> recordType,
      TimeRangeFilter timeRangeFilter,
      Set<DataOrigin> dataOriginFilter,
      boolean ascendingOrder,
      int pageSize,
      String pageToken) {
    this.recordType = recordType;
    this.timeRangeFilter = timeRangeFilter;
    this.dataOriginFilter = dataOriginFilter;
    this.ascendingOrder = ascendingOrder;
    this.pageSize = pageSize;
    this.pageToken = pageToken;
  }

  public Class<T> getRecordType() {
    return recordType;
  }

  public TimeRangeFilter getTimeRangeFilter() {
    return timeRangeFilter;
  }

  public Set<DataOrigin> getDataOriginFilter() {
    return dataOriginFilter;
  }

  public boolean getAscendingOrder() {
    return ascendingOrder;
  }

  public int getPageSize() {
    return pageSize;
  }

  public String getPageToken() {
    return pageToken;
  }
}
