package androidx.health.connect.client.metadata;

import java.time.Instant;

/** Test mirror of Jetpack {@code Metadata}. */
public final class Metadata {
  public static final Metadata EMPTY = new Metadata("", null, Instant.EPOCH, null, 0L, null, 0);

  private final String id;
  private final DataOrigin dataOrigin;
  private final Instant lastModifiedTime;
  private final String clientRecordId;

  public Metadata(
      String id,
      DataOrigin dataOrigin,
      Instant lastModifiedTime,
      String clientRecordId,
      long clientRecordVersion,
      Object device,
      int recordingMethod) {
    this.id = id;
    this.dataOrigin = dataOrigin;
    this.lastModifiedTime = lastModifiedTime;
    this.clientRecordId = clientRecordId;
  }

  public Metadata(String id, String clientRecordId, DataOrigin dataOrigin) {
    this(id, dataOrigin, Instant.now(), clientRecordId, 0L, null, 0);
  }

  public String getId() {
    return id;
  }

  public DataOrigin getDataOrigin() {
    return dataOrigin;
  }

  public Instant getLastModifiedTime() {
    return lastModifiedTime;
  }

  public String getClientRecordId() {
    return clientRecordId;
  }
}
