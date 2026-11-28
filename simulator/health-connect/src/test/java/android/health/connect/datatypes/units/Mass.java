package android.health.connect.datatypes.units;

/** Test mirror of platform {@code Mass}. */
public final class Mass implements Comparable<Mass> {
  private final double grams;

  private Mass(double grams) {
    this.grams = grams;
  }

  public static Mass fromGrams(double grams) {
    return new Mass(grams);
  }

  public double getInGrams() {
    return grams;
  }

  @Override
  public int compareTo(Mass other) {
    return Double.compare(this.grams, other.grams);
  }
}
