package android.health.connect.datatypes;

import java.time.Instant;

/** Test mirror of platform {@code Metadata}. */
public final class Metadata {
  private final String id;
  private final String clientRecordId;
  private final DataOrigin dataOrigin;
  private final Instant lastModifiedTime;

  Metadata(String id, String clientRecordId, DataOrigin dataOrigin, Instant lastModifiedTime) {
    this.id = id;
    this.clientRecordId = clientRecordId;
    this.dataOrigin = dataOrigin;
    this.lastModifiedTime = lastModifiedTime;
  }

  public String getId() {
    return id;
  }

  public String getClientRecordId() {
    return clientRecordId;
  }

  public DataOrigin getDataOrigin() {
    return dataOrigin;
  }

  public Instant getLastModifiedTime() {
    return lastModifiedTime;
  }

  public static final class Builder {
    private String id = "";
    private String clientRecordId;
    private DataOrigin dataOrigin;
    private Instant lastModifiedTime = Instant.EPOCH;

    public Builder setId(String id) {
      this.id = id;
      return this;
    }

    public Builder setClientRecordId(String clientRecordId) {
      this.clientRecordId = clientRecordId;
      return this;
    }

    public Builder setDataOrigin(DataOrigin dataOrigin) {
      this.dataOrigin = dataOrigin;
      return this;
    }

    public Builder setLastModifiedTime(Instant lastModifiedTime) {
      this.lastModifiedTime = lastModifiedTime;
      return this;
    }

    public Metadata build() {
      return new Metadata(id, clientRecordId, dataOrigin, lastModifiedTime);
    }
  }
}
