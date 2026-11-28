package androidx.health.connect.client.units;

/** Test mirror of Jetpack {@code Energy}. */
public final class Energy {
  private final double kilocalories;

  private Energy(double kilocalories) {
    this.kilocalories = kilocalories;
  }

  public static Energy kilocalories(double kcal) {
    return new Energy(kcal);
  }

  public double getInKilocalories() {
    return kilocalories;
  }
}
