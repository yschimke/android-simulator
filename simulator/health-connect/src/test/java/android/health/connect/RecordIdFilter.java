package android.health.connect;

import android.health.connect.datatypes.Record;

/** Test mirror of platform {@code RecordIdFilter}. */
public class RecordIdFilter {
  private final Class<? extends Record> recordType;
  private final String id;
  private final String clientRecordId;

  RecordIdFilter(Class<? extends Record> recordType, String id, String clientRecordId) {
    this.recordType = recordType;
    this.id = id;
    this.clientRecordId = clientRecordId;
  }

  public static RecordIdFilter fromId(Class<? extends Record> recordType, String id) {
    return new RecordIdFilter(recordType, id, null);
  }

  public static RecordIdFilter fromClientRecordId(
      Class<? extends Record> recordType, String clientRecordId) {
    return new RecordIdFilter(recordType, null, clientRecordId);
  }

  public Class<? extends Record> getRecordType() {
    return recordType;
  }

  public String getId() {
    return id;
  }

  public String getClientRecordId() {
    return clientRecordId;
  }
}
