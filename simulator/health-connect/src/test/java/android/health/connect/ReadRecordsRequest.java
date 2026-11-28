package android.health.connect;

import android.health.connect.datatypes.Record;

/** Test mirror of platform {@code ReadRecordsRequest}. */
public abstract class ReadRecordsRequest<T extends Record> {
  private final Class<T> recordType;

  protected ReadRecordsRequest(Class<T> recordType) {
    this.recordType = recordType;
  }

  public Class<T> getRecordType() {
    return recordType;
  }
}
