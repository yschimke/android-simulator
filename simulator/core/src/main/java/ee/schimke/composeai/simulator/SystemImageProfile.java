package ee.schimke.composeai.simulator;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Emulator-style system image profiles controlling which Google Mobile Services (GMS), Play Store,
 * ATD, and API-level-gated platform/Mainline capabilities are enabled on the simulated device.
 *
 * <p>Mirrors the Android SDK Manager / Emulator system-image tags:
 *
 * <ul>
 *   <li>{@link #GOOGLE_APIS_PLAYSTORE} ({@code google_apis_playstore}, aliases {@code playstore},
 *       {@code play}) — default: Google Play services + Play Store (Billing, In-App Updates/Reviews).
 *   <li>{@link #GOOGLE_APIS} ({@code google_apis}, aliases {@code google}, {@code gms}) — Google
 *       Play services without Play Store.
 *   <li>{@link #GOOGLE_ATD} ({@code google_atd}) — Google Automated Test Device (GMS, no Play
 *       Store, headless test profile).
 *   <li>{@link #AOSP} ({@code aosp}, alias {@code default}) — pure AOSP with no GMS or Play Store.
 *   <li>{@link #AOSP_ATD} ({@code aosp_atd}, alias {@code atd}) — AOSP Automated Test Device.
 * </ul>
 */
public enum SystemImageProfile {
  AOSP("aosp", false, false, false),
  AOSP_ATD("aosp_atd", false, false, true),
  GOOGLE_APIS("google_apis", true, false, false),
  GOOGLE_ATD("google_atd", true, false, true),
  GOOGLE_APIS_PLAYSTORE("google_apis_playstore", true, true, false);

  /** System property set by {@code --image <profile>}. Defaults to {@code google_apis_playstore}. */
  public static final String PROPERTY = "composeai.simulator.image";

  /** Capabilities that may be gated by system image profile and/or Android API level. */
  public enum Capability {
    /** {@code com.google.android.gms} availability and GMS client modules. */
    GMS(true, false, 1),
    /** {@code com.android.vending}, Play Billing, and Play Core (In-App Updates & Reviews). */
    PLAY_STORE(true, true, 1),
    /** Automated Test Device minimal UI/system profile. */
    ATD(false, false, 1),
    /** Platform Credential Manager ({@code android.credentials}, Android 14 / API 34+). */
    CREDENTIAL_MANAGER_PLATFORM(false, false, 34),
    /** Platform Health Connect Mainline module ({@code android.health.connect}, API 34+). */
    HEALTH_CONNECT_PLATFORM(false, false, 34),
    /** Play Store Health Connect APK on pre-Android 14 devices (API 26..33). */
    HEALTH_CONNECT_PLAY_APP(true, true, 26),
    /** System Photo Picker ({@code MediaStore.ACTION_PICK_IMAGES}, Android 13 / API 33+). */
    PHOTO_PICKER(false, false, 33),
    /** Per-app language preferences (Android 13 / API 33+). */
    PER_APP_LANGUAGE(false, false, 33),
    /** Dynamic color / Material You (Android 12 / API 31+). */
    DYNAMIC_COLOR(false, false, 31);

    final boolean requiresGms;
    final boolean requiresPlayStore;
    final int minSdk;

    Capability(boolean requiresGms, boolean requiresPlayStore, int minSdk) {
      this.requiresGms = requiresGms;
      this.requiresPlayStore = requiresPlayStore;
      this.minSdk = minSdk;
    }

    public int minSdk() {
      return minSdk;
    }
  }

  public final String id;
  private final boolean gms;
  private final boolean playStore;
  private final boolean atd;

  SystemImageProfile(String id, boolean gms, boolean playStore, boolean atd) {
    this.id = id;
    this.gms = gms;
    this.playStore = playStore;
    this.atd = atd;
  }

  public boolean hasGms() {
    return gms;
  }

  public boolean hasPlayStore() {
    return playStore;
  }

  public boolean isAtd() {
    return atd;
  }

  /**
   * Whether this image profile supports {@code capability} at {@code apiLevel}.
   *
   * <p>Combines image-level flags (GMS / Play Store / ATD) with Android API-level availability.
   */
  public boolean supports(Capability capability, int apiLevel) {
    if (apiLevel < capability.minSdk) return false;
    if (capability == Capability.ATD) return atd;
    if (capability == Capability.HEALTH_CONNECT_PLAY_APP) {
      return playStore && apiLevel >= 26 && apiLevel < 34;
    }
    if (capability.requiresGms && !gms) return false;
    if (capability.requiresPlayStore && !playStore) return false;
    return true;
  }

  /**
   * Whether Health Connect is available at {@code apiLevel} (either via the Android 14+ platform
   * Mainline module on any image, or via the Play Store app on API 26–33 Play Store images).
   */
  public boolean supportsHealthConnect(int apiLevel) {
    return supports(Capability.HEALTH_CONNECT_PLATFORM, apiLevel)
        || supports(Capability.HEALTH_CONNECT_PLAY_APP, apiLevel);
  }

  private static volatile SystemImageProfile override;

  /** Active profile for this simulator process (from {@link #PROPERTY}, or override in tests). */
  public static SystemImageProfile current() {
    SystemImageProfile forced = override;
    if (forced != null) return forced;
    String raw = System.getProperty(PROPERTY);
    if (raw == null || raw.trim().isEmpty()) return GOOGLE_APIS_PLAYSTORE;
    return parse(raw);
  }

  /** Overrides the active profile (primarily for unit tests); pass {@code null} to clear. */
  public static void setForTest(SystemImageProfile profile) {
    override = profile;
  }

  /** Parses canonical image IDs and short emulator aliases. */
  public static SystemImageProfile parse(String raw) {
    if (raw == null || raw.trim().isEmpty()) return GOOGLE_APIS_PLAYSTORE;
    String key = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    switch (key) {
      case "aosp":
      case "default":
        return AOSP;
      case "aosp_atd":
      case "atd":
        return AOSP_ATD;
      case "google_apis":
      case "google":
      case "gms":
        return GOOGLE_APIS;
      case "google_atd":
      case "atd_google":
        return GOOGLE_ATD;
      case "google_apis_playstore":
      case "playstore":
      case "play":
        return GOOGLE_APIS_PLAYSTORE;
      default:
        throw new IllegalArgumentException(
            "unknown system image profile \"" + raw + "\": one of " + canonicalIds());
    }
  }

  public static String canonicalIds() {
    StringBuilder sb = new StringBuilder();
    for (SystemImageProfile p : values()) {
      if (sb.length() > 0) sb.append(", ");
      sb.append(p.id);
    }
    return sb.toString();
  }

  /** JSON description of this profile and its enabled capabilities at {@code apiLevel}. */
  public JSONObject describe(int apiLevel) {
    try {
      JSONArray caps = new JSONArray();
      for (Capability c : Capability.values()) {
        if (supports(c, apiLevel)) caps.put(c.name().toLowerCase(Locale.ROOT));
      }
      return new JSONObject()
          .put("profile", id)
          .put("sdk", apiLevel)
          .put("hasGms", gms)
          .put("hasPlayStore", playStore)
          .put("isAtd", atd)
          .put("capabilities", caps);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
