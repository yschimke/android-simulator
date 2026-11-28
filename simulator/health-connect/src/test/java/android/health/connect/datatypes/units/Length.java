package android.health.connect.datatypes.units;

/** Test mirror of platform {@code Length}. */
public final class Length implements Comparable<Length> {
  private final double meters;

  private Length(double meters) {
    this.meters = meters;
  }

  public static Length fromMeters(double meters) {
    return new Length(meters);
  }

  public double getInMeters() {
    return meters;
  }

  @Override
  public int compareTo(Length other) {
    return Double.compare(this.meters, other.meters);
  }
}
