package androidx.health.connect.client.changes;

import androidx.health.connect.client.records.Record;

/** Test mirror of Jetpack {@code UpsertionChange}. */
public final class UpsertionChange implements Change {
  private final Record record;

  public UpsertionChange(Record record) {
    this.record = record;
  }

  public Record getRecord() {
    return record;
  }
}
