package androidx.health.connect.client.units;

/** Test mirror of Jetpack {@code Mass}. */
public final class Mass {
  private final double kilograms;

  private Mass(double kilograms) {
    this.kilograms = kilograms;
  }

  public static Mass kilograms(double kg) {
    return new Mass(kg);
  }

  public double getInKilograms() {
    return kilograms;
  }
}
