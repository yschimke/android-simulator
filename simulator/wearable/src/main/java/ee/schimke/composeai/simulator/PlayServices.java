package ee.schimke.composeai.simulator;

import java.util.Locale;

/**
 * The Google Play services the simulated device has, as its availability checks report it: by
 * default installed and current, as on a phone or watch with Play services, so an app that gates
 * code on {@code isGooglePlayServicesAvailable(context) == SUCCESS} takes that path. {@code launch
 * --play-services none|outdated|disabled|invalid} (and the {@code playServices} command) make it
 * missing or broken instead, for an app's error paths.
 *
 * <p>Only availability: {@link ee.schimke.composeai.simulator.shadows.gms.ShadowGooglePlayServicesUtilLight} answers the status and APK
 * version every {@code GoogleApiAvailability} / {@code GooglePlayServicesUtil} check comes down
 * to, {@link ee.schimke.composeai.simulator.shadows.gms.ShadowGoogleApiAvailability} answers {@code checkApiAvailability}, and {@link
 * PlayServicesPackages} are what {@code PackageManager} shows. No Play services API itself is here: under
 * {@code --pair} or {@code --data-layer agent} the Wearable Data Layer is ({@link DataLayer}), and
 * every other API is reported unavailable rather than left to fail binding a service that does not
 * exist. Plain JVM code, no Android or Play services types: tested on the JVM, and readable outside
 * the sandbox.
 */
public final class PlayServices {

  /** The launch's state ({@code launch --play-services}); installed when unset. */
  static final String PROPERTY = "composeai.simulator.playServices";

  static final String GMS_PACKAGE = "com.google.android.gms";
  static final String STORE_PACKAGE = "com.android.vending";

  /**
   * Play services 26.48.32, a release from late 2026: newer than any app's client library, and new
   * enough for Restore Credentials' {@code largeBlob} (26.43). The version code and name an Android
   * 37.2 Google Play emulator reports for it ({@code dumpsys package com.google.android.gms}).
   */
  static final int VERSION_CODE = 264_832_038;

  static final String VERSION_NAME = "26.48.32 (260800-1038320082)";

  /**
   * {@link State#OUTDATED}'s version: 11.9.75, older than the 12.4.51 every current client library
   * ({@code GOOGLE_PLAY_SERVICES_VERSION_CODE}) requires.
   */
  static final int OUTDATED_VERSION_CODE = 11_975_035;

  static final String OUTDATED_VERSION_NAME = "11.9.75 (040700-0)";

  /**
   * The Play Store's version, shown in {@code PackageManager} beside Play services: the one beside
   * Play services 26.48.32 on that emulator.
   */
  static final int STORE_VERSION_CODE = 85_501_940;

  static final String STORE_VERSION_NAME = "55.0.19-34 [0] [PR] 1042324153";

  // ConnectionResult codes.
  public static final int SUCCESS = 0;
  public static final int SERVICE_MISSING = 1;
  static final int SERVICE_VERSION_UPDATE_REQUIRED = 2;
  static final int SERVICE_DISABLED = 3;
  static final int SERVICE_INVALID = 9;
  public static final int API_UNAVAILABLE = 16;

  /** What the device's Play services are, and the {@code ConnectionResult} each reports. */
  public enum State {
    /** Installed, enabled and current: {@code SUCCESS}. */
    INSTALLED("installed", SUCCESS),
    /** Not installed (a device without Google services): {@code SERVICE_MISSING}. */
    NONE("none", SERVICE_MISSING),
    /** Installed but older than the app needs: {@code SERVICE_VERSION_UPDATE_REQUIRED}. */
    OUTDATED("outdated", SERVICE_VERSION_UPDATE_REQUIRED),
    /** Installed but disabled in Settings: {@code SERVICE_DISABLED}. */
    DISABLED("disabled", SERVICE_DISABLED),
    /** Installed but not genuine (wrong signature): {@code SERVICE_INVALID}. */
    INVALID("invalid", SERVICE_INVALID);

    final String id;
    final int status;

    State(String id, int status) {
      this.id = id;
      this.status = status;
    }

    /** The state named [id] (as {@code launch --play-services} takes it). */
    static State parse(String id) {
      String key = id.trim().toLowerCase(Locale.ROOT);
      for (State state : values()) if (state.id.equals(key)) return state;
      if (key.equals("missing")) return NONE;
      throw new IllegalArgumentException(
          "unknown Play services state \"" + id + "\": one of " + ids());
    }

    static String ids() {
      StringBuilder out = new StringBuilder();
      for (State state : values()) {
        if (out.length() > 0) out.append(", ");
        out.append(state.id);
      }
      return out.toString();
    }
  }

  private static volatile State state = fromProperty();

  private static State fromProperty() {
    String value = System.getProperty(PROPERTY);
    if (value != null && !value.isEmpty()) return State.parse(value);
    return SystemImageProfile.current().hasGms() ? State.INSTALLED : State.NONE;
  }

  static State state() {
    return state;
  }

  /** Changes the state for every check from now on (the {@code playServices} command). */
  public static void set(State next) {
    state = next;
  }

  /**
   * Whether the simulated device is a watch ({@code --form-factor wear}), whose Play services lacks
   * some APIs a phone's has (Block Store, SMS Retriever, the advertising ID, Pay and more; measured
   * on Wear OS 6).
   */
  public static boolean onWatch() {
    return "wear"
        .equalsIgnoreCase(System.getProperty("composeai.simulator.formFactor", "phone").trim());
  }

  /**
   * Play services' failure for a client of [api] on a device without it: {@code API_NOT_CONNECTED}
   * (17) with its connection result.
   */
  public static String apiUnavailableMessage(String api) {
    return "API: "
        + api
        + " is not available on this device. Connection failed with: ConnectionResult{"
        + "statusCode=API_UNAVAILABLE, resolution=null, message=null}";
  }

  /**
   * {@code isGooglePlayServicesAvailable(context, minApkVersion)}: as Play services' own check
   * compares versions, by their first digits (a version code's last three are the build variant).
   */
  public static int status(int minApkVersion) {
    State current = state;
    if (current != State.INSTALLED) return current.status;
    return minApkVersion / 1000 > VERSION_CODE / 1000 ? SERVICE_VERSION_UPDATE_REQUIRED : SUCCESS;
  }

  /** {@code getApkVersion}: the installed version code, 0 with none installed. */
  public static int apkVersion() {
    switch (state) {
      case NONE:
        return 0;
      case OUTDATED:
        return OUTDATED_VERSION_CODE;
      default:
        return VERSION_CODE;
    }
  }

  static String versionName() {
    switch (state) {
      case NONE:
        return null;
      case OUTDATED:
        return OUTDATED_VERSION_NAME;
      default:
        return VERSION_NAME;
    }
  }

  /** Whether {@code PackageManager} lists Play services and the Play Store. */
  static boolean installed() {
    return state != State.NONE;
  }

  /** Whether Play services' {@code ApplicationInfo.enabled} is set. */
  static boolean enabled() {
    return state != State.DISABLED;
  }

  private static final java.util.concurrent.CopyOnWriteArrayList<
          java.util.function.Predicate<Object>>
      simulatedApis = new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * Registers a predicate matching client instances belonging to a simulated GMS API module so
   * {@code GoogleApiAvailability.checkApiAvailability} reports them available.
   */
  public static void registerSimulatedApi(java.util.function.Predicate<Object> predicate) {
    if (predicate != null) simulatedApis.addIfAbsent(predicate);
  }

  /** Whether any modular GMS simulator registered a predicate matching {@code api}. */
  public static boolean isSimulatedApi(Object api) {
    if (api == null) return false;
    for (java.util.function.Predicate<Object> predicate : simulatedApis) {
      if (predicate.test(api)) return true;
    }
    return false;
  }

  /**
   * {@code checkApiAvailability}'s answer for one API: Play services' own status when it is not
   * {@code SUCCESS}; otherwise success for an API the simulator implements ([simulated]) and
   * {@code API_UNAVAILABLE} for any other, which no service here could connect.
   */
  public static int apiStatus(boolean simulated) {
    int status = status(0);
    if (status != SUCCESS) return status;
    return simulated ? SUCCESS : API_UNAVAILABLE;
  }

  private PlayServices() {}
}
