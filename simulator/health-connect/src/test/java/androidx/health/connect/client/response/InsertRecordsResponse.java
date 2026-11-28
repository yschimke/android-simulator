package androidx.health.connect.client.response;

import java.util.List;

/** Test mirror of Jetpack {@code InsertRecordsResponse}. */
public final class InsertRecordsResponse {
  private final List<String> recordIdsList;

  public InsertRecordsResponse(List<String> recordIdsList) {
    this.recordIdsList = recordIdsList;
  }

  public List<String> getRecordIdsList() {
    return recordIdsList;
  }
}
