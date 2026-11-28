package androidx.health.connect.client.changes;

/** Test mirror of Jetpack {@code DeletionChange}. */
public final class DeletionChange implements Change {
  private final String recordId;

  public DeletionChange(String recordId) {
    this.recordId = recordId;
  }

  public String getRecordId() {
    return recordId;
  }
}
