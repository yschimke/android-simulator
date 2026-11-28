package androidx.health.connect.client.metadata;

/** Test mirror of Jetpack {@code DataOrigin}. */
public final class DataOrigin {
  private final String packageName;

  public DataOrigin(String packageName) {
    this.packageName = packageName;
  }

  public String getPackageName() {
    return packageName;
  }
}
