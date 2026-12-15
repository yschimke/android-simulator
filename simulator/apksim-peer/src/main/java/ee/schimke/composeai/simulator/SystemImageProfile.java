package ee.schimke.composeai.simulator;

/**
 * apksim's stand-in for the simulator's system image: the peer serves the Wearable API itself, so
 * to the shared Data Layer this image has Play services.
 */
final class SystemImageProfile {
  private static final SystemImageProfile CURRENT = new SystemImageProfile();

  private SystemImageProfile() {}

  static SystemImageProfile current() {
    return CURRENT;
  }

  boolean hasGms() {
    return true;
  }
}
