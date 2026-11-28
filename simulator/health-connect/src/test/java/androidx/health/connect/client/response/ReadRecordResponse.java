package androidx.health.connect.client.response;

import androidx.health.connect.client.records.Record;

/** Test mirror of Jetpack {@code ReadRecordResponse}. */
public final class ReadRecordResponse<T extends Record> {
  private final T record;

  public ReadRecordResponse(T record) {
    this.record = record;
  }

  public T getRecord() {
    return record;
  }
}
