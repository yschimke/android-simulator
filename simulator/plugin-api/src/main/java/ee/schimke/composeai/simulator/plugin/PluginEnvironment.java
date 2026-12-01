package ee.schimke.composeai.simulator.plugin;

/**
 * Read-only view of the simulated device's image profile, Android API level, capabilities, and
 * launch properties. Safe to query both outside the sandbox (during {@link
 * SimulatorPlugin#configureSandbox}) and inside the sandbox.
 */
public interface PluginEnvironment {

  /** Canonical system image profile identifier (for example, {@code google_apis_playstore}). */
  String imageProfile();

  /** Simulated Android SDK API level (for example, {@code 36}). */
  int apiLevel();

  /** Whether the simulated image and API level support {@code capability}. */
  boolean supports(SimulatorCapability capability);

  /**
   * Whether Health Connect is available on this simulated device, either via the Android 14+
   * platform Mainline module or via the Play Store app on API 26..33.
   */
  default boolean supportsHealthConnect() {
    return supports(SimulatorCapability.HEALTH_CONNECT_PLATFORM)
        || supports(SimulatorCapability.HEALTH_CONNECT_PLAY_APP);
  }

  /** Reads a launch/JVM system property, or returns {@code null} when unset. */
  String property(String key);

  /** Reads a launch/JVM system property, or returns {@code defaultValue} when unset or empty. */
  default String property(String key, String defaultValue) {
    String value = property(key);
    return value == null || value.isEmpty() ? defaultValue : value;
  }
}
