package android.health.connect.datatypes;

/** Test mirror of platform {@code Record}. */
public abstract class Record {
  private final Metadata metadata;

  protected Record(Metadata metadata) {
    this.metadata = metadata;
  }

  public Metadata getMetadata() {
    return metadata;
  }
}
