package ee.schimke.composeai.simulator;

import java.util.Locale;

/**
 * The Wear OS companion app a simulated phone has installed, if any ({@code launch
 * --wear-companion}). On a real phone the Wearable Data Layer exists only once one is installed:
 * Play services turns its wearable module on for the Pixel Watch app, Samsung's Galaxy Wearable or
 * the older Wear OS app, and without one every {@code Wearable} client call fails with {@code
 * API_NOT_CONNECTED} ({@code "API: Wearable.API is not available on this device"}) and {@code
 * checkApiAvailability} reports {@code API_UNAVAILABLE}. Apps that assume a phone always has the
 * Data Layer crash or hang there; this is how the simulator shows it.
 *
 * <p>By default a phone launched alone has none, and a phone paired with a watch ({@code --pair},
 * several {@code --app} devices, or {@code --data-layer agent}) has the Pixel Watch app. A watch
 * always has the Data Layer: the choice is the phone's, and a watch ignores it. The package is what
 * {@code PackageManager} lists and what {@code NodeClient.getCompanionPackageForNode} names for a
 * connected watch.
 *
 * <p>Plain JVM code, no Android or Play services types: tested on the JVM, and readable outside the
 * sandbox.
 */
public final class WearCompanionApp {

  /** The launch's choice ({@code launch --wear-companion}); see {@link #current()} when unset. */
  public static final String PROPERTY = "composeai.simulator.wearCompanion";

  /** The companion apps a phone can have. */
  public enum Kind {
    /** No companion app: the Wearable API is unavailable on the phone. */
    NONE("none", null, null, null),
    /** The Pixel Watch app, as a phone paired with a Pixel Watch has it. */
    PIXEL("pixel", "com.google.android.apps.wear.companion", "Pixel Watch", "2.1.0.576785526"),
    /** Samsung's Galaxy Wearable, as a phone paired with a Galaxy Watch has it. */
    SAMSUNG(
        "samsung", "com.samsung.android.app.watchmanager", "Galaxy Wearable", "2.2.62.24101161"),
    /**
     * The older Wear OS app ("Wear OS by Google"), the companion for other Wear OS watches. Niche:
     * accepted but not advertised, as it behaves as {@link #SAMSUNG} but for its package.
     */
    WEAR_OS("wearos", "com.google.android.wearable.app", "Wear OS", "2.81.0.578312461");

    public final String id;
    /** The app's package; null for {@link #NONE}. */
    public final String packageName;

    public final String label;
    public final String versionName;

    Kind(String id, String packageName, String label, String versionName) {
      this.id = id;
      this.packageName = packageName;
      this.label = label;
      this.versionName = versionName;
    }

    public boolean installed() {
      return this != NONE;
    }

    /** The kind named [id] (as {@code launch --wear-companion} takes it). */
    public static Kind parse(String id) {
      String key = id.trim().toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
      for (Kind kind : values()) if (kind.id.equals(key)) return kind;
      switch (key) {
        case "pixelwatch":
        case "google":
          return PIXEL;
        case "galaxy":
        case "galaxywearable":
        case "watchmanager":
          return SAMSUNG;
        case "wear":
        case "wearosbygoogle":
          return WEAR_OS;
        case "missing":
        case "uninstalled":
          return NONE;
        default:
          throw new IllegalArgumentException(
              "unknown Wear OS companion \"" + id + "\": one of " + ids());
      }
    }

    /** The ids {@link #parse} takes, comma-separated. */
    public static String ids() {
      StringBuilder out = new StringBuilder();
      for (Kind kind : values()) {
        if (out.length() > 0) out.append(", ");
        out.append(kind.id);
      }
      return out.toString();
    }
  }

  /**
   * The phone's companion app: {@link #PROPERTY} when set, else the Pixel Watch app when the
   * launch pairs this device with a watch ({@link DataLayerLink#enabled()}), else none.
   */
  public static Kind current() {
    return resolve(System.getProperty(PROPERTY), DataLayerLink.enabled());
  }

  /** {@link #current()}'s rule, for tests: [property] when set, else by [paired]. */
  static Kind resolve(String property, boolean paired) {
    if (property != null && !property.trim().isEmpty()) return Kind.parse(property);
    return paired ? Kind.PIXEL : Kind.NONE;
  }

  /**
   * Whether this device has the Wearable API at all, Play services aside: a watch always does, a
   * phone only with a companion app.
   */
  public static boolean wearableApi(boolean watch) {
    return watch || current().installed();
  }

  /**
   * The {@code ConnectionResult} code a Wearable call gets: Play services' own status when that is
   * not {@code SUCCESS} (missing, outdated, ...), else {@code API_UNAVAILABLE} on a phone without a
   * companion app, else {@code SUCCESS}.
   */
  public static int apiStatus(boolean watch) {
    int playServices = PlayServices.status(0);
    if (playServices != PlayServices.SUCCESS) return playServices;
    return wearableApi(watch) ? PlayServices.SUCCESS : PlayServices.API_UNAVAILABLE;
  }

  /** {@code CommonStatusCodes.API_NOT_CONNECTED}: what a Wearable call fails with. */
  public static final int API_NOT_CONNECTED = 17;

  /**
   * The message of the {@code ApiException} a Wearable call fails with, word for word as Play
   * services words it, for a {@code ConnectionResult} [status] other than {@code SUCCESS}.
   */
  public static String unavailableMessage(int status) {
    return "API: Wearable.API is not available on this device. Connection failed with: "
        + "ConnectionResult{statusCode="
        + statusName(status)
        + ", resolution=null, message=null}";
  }

  static String statusName(int status) {
    switch (status) {
      case PlayServices.SERVICE_MISSING:
        return "SERVICE_MISSING";
      case PlayServices.SERVICE_VERSION_UPDATE_REQUIRED:
        return "SERVICE_VERSION_UPDATE_REQUIRED";
      case PlayServices.SERVICE_DISABLED:
        return "SERVICE_DISABLED";
      case PlayServices.SERVICE_INVALID:
        return "SERVICE_INVALID";
      case PlayServices.API_UNAVAILABLE:
        return "API_UNAVAILABLE";
      default:
        return "UNKNOWN_ERROR_CODE(" + status + ")";
    }
  }

  private WearCompanionApp() {}
}
