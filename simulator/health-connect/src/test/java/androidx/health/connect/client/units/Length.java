package androidx.health.connect.client.units;

/** Test mirror of Jetpack {@code Length}. */
public final class Length {
  private final double meters;

  private Length(double meters) {
    this.meters = meters;
  }

  public static Length meters(double meters) {
    return new Length(meters);
  }

  public double getInMeters() {
    return meters;
  }
}
