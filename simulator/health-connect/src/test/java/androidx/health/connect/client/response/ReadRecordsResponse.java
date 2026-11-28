package androidx.health.connect.client.response;

import androidx.health.connect.client.records.Record;
import java.util.List;

/** Test mirror of Jetpack {@code ReadRecordsResponse}. */
public final class ReadRecordsResponse<T extends Record> {
  private final List<T> records;
  private final String pageToken;

  public ReadRecordsResponse(List<T> records, String pageToken) {
    this.records = records;
    this.pageToken = pageToken;
  }

  public List<T> getRecords() {
    return records;
  }

  public String getPageToken() {
    return pageToken;
  }
}
