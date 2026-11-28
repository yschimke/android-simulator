package android.health.connect;

import android.health.connect.datatypes.Record;
import java.util.List;

/** Test mirror of platform {@code ReadRecordsResponse}. */
public class ReadRecordsResponse<T extends Record> {
  private final List<T> records;
  private final long nextPageToken;

  public ReadRecordsResponse(List<T> records, long nextPageToken) {
    this.records = records;
    this.nextPageToken = nextPageToken;
  }

  public List<T> getRecords() {
    return records;
  }

  public long getNextPageToken() {
    return nextPageToken;
  }
}
