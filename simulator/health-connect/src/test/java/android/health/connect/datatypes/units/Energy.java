package android.health.connect.datatypes.units;

/** Test mirror of platform {@code Energy}. */
public final class Energy implements Comparable<Energy> {
  private final double calories;

  private Energy(double calories) {
    this.calories = calories;
  }

  public static Energy fromCalories(double calories) {
    return new Energy(calories);
  }

  public double getInCalories() {
    return calories;
  }

  @Override
  public int compareTo(Energy other) {
    return Double.compare(this.calories, other.calories);
  }
}
