package android.health.connect.datatypes;

/** Test mirror of platform {@code DataOrigin}. */
public final class DataOrigin {
  private final String packageName;

  DataOrigin(String packageName) {
    this.packageName = packageName;
  }

  public String getPackageName() {
    return packageName;
  }

  public static final class Builder {
    private String packageName;

    public Builder setPackageName(String packageName) {
      this.packageName = packageName;
      return this;
    }

    public DataOrigin build() {
      return new DataOrigin(packageName);
    }
  }
}
