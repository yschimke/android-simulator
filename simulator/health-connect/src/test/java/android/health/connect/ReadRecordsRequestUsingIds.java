package android.health.connect;

import android.health.connect.datatypes.Record;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Test mirror of platform {@code ReadRecordsRequestUsingIds}. */
public final class ReadRecordsRequestUsingIds<T extends Record> extends ReadRecordsRequest<T> {
  private final List<RecordIdFilter> recordIdFilters;

  ReadRecordsRequestUsingIds(Class<T> recordType, List<RecordIdFilter> recordIdFilters) {
    super(recordType);
    this.recordIdFilters = Collections.unmodifiableList(new ArrayList<>(recordIdFilters));
  }

  public List<RecordIdFilter> getRecordIdFilters() {
    return recordIdFilters;
  }

  public static final class Builder<T extends Record> {
    private final Class<T> recordType;
    private final List<RecordIdFilter> filters = new ArrayList<>();

    public Builder(Class<T> recordType) {
      this.recordType = recordType;
    }

    public Builder<T> addId(String id) {
      filters.add(RecordIdFilter.fromId(recordType, id));
      return this;
    }

    public Builder<T> addClientRecordId(String clientRecordId) {
      filters.add(RecordIdFilter.fromClientRecordId(recordType, clientRecordId));
      return this;
    }

    public ReadRecordsRequestUsingIds<T> build() {
      return new ReadRecordsRequestUsingIds<>(recordType, filters);
    }
  }
}
