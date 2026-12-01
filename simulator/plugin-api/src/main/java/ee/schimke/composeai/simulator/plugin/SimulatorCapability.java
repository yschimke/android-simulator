package ee.schimke.composeai.simulator.plugin;

/**
 * Capabilities of the simulated device image and Android API level that plugins can gate on via
 * {@link PluginEnvironment#supports(SimulatorCapability)}.
 */
public enum SimulatorCapability {
  /** Google Play services ({@code com.google.android.gms}) and GMS client modules. */
  GMS,
  /** Google Play Store ({@code com.android.vending}), Play Billing, Play Core, Install Referrer. */
  PLAY_STORE,
  /** Automated Test Device minimal UI/system profile. */
  ATD,
  /** Platform Credential Manager ({@code android.credentials}, Android 14 / API 34+). */
  CREDENTIAL_MANAGER_PLATFORM,
  /** Platform Health Connect Mainline module ({@code android.health.connect}, API 34+). */
  HEALTH_CONNECT_PLATFORM,
  /** Play Store Health Connect APK on pre-Android 14 devices (API 26..33). */
  HEALTH_CONNECT_PLAY_APP,
  /** System Photo Picker ({@code MediaStore.ACTION_PICK_IMAGES}, Android 13 / API 33+). */
  PHOTO_PICKER,
  /** Per-app language preferences (Android 13 / API 33+). */
  PER_APP_LANGUAGE,
  /** Dynamic color / Material You (Android 12 / API 31+). */
  DYNAMIC_COLOR
}
