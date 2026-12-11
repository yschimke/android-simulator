package ee.schimke.composeai.simulator;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.util.Base64;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * {@code com.google.android.gms} and {@code com.android.vending} in {@code PackageManager}, as a
 * device with Play services lists them, at {@link PlayServices}' version: what an app reading
 * {@code getPackageInfo("com.google.android.gms", 0).versionCode}, or checking the Play Store is
 * there before opening a {@code market://} link, sees. Play services has no components; the Play
 * Store has one activity, for {@code market:} links ({@link #STORE_ACTIVITY}). Absent with {@code
 * --play-services none}; disabled with {@code disabled}.
 */
final class PlayServicesPackages {

  /**
   * The Play Store's details page, which a {@code market://details?id=…} link opens: a stand-in of
   * {@link SystemApps}, answered by {@code Handoffs}.
   */
  static final ComponentName STORE_ACTIVITY =
      new ComponentName(
          PlayServices.STORE_PACKAGE, "com.google.android.finsky.activities.MainActivity");

  /** Installs, updates or removes both packages to match {@link PlayServices#state()}. */
  static void sync(Context context) {
    ShadowPackageManager packages = Shadow.extract(context.getPackageManager());
    if (!PlayServices.installed()) {
      packages.removeActivity(STORE_ACTIVITY);
      SystemApps.standIn(PlayServices.STORE_PACKAGE, false);
      packages.removePackage(PlayServices.GMS_PACKAGE);
      packages.removePackage(PlayServices.STORE_PACKAGE);
      return;
    }
    packages.installPackage(
        withFontsProvider(
            info(
                PlayServices.GMS_PACKAGE,
                PlayServices.apkVersion(),
                PlayServices.versionName(),
                PlayServices.enabled())));
    if (SystemImageProfile.current().hasPlayStore()) {
      PackageInfo store =
          info(
              PlayServices.STORE_PACKAGE,
              PlayServices.STORE_VERSION_CODE,
              PlayServices.STORE_VERSION_NAME,
              true);
      packages.installPackage(store);
      SystemApps.addActivity(packages, store.applicationInfo, STORE_ACTIVITY, marketFilter());
      SystemApps.standIn(PlayServices.STORE_PACKAGE, true);
    } else {
      packages.removeActivity(STORE_ACTIVITY);
      SystemApps.standIn(PlayServices.STORE_PACKAGE, false);
      packages.removePackage(PlayServices.STORE_PACKAGE);
    }
    // installPackage leaves the enabled setting as it was; disabled is that setting on a device.
    context
        .getPackageManager()
        .setApplicationEnabledSetting(
        PlayServices.GMS_PACKAGE,
        PlayServices.enabled()
            ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            : PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        0);
  }

  /**
   * The {@code playServices} command: switches to [state] from now on, as installing, updating,
   * disabling or uninstalling Play services on a device would, with the package broadcasts that go
   * with it. An app that cached an earlier answer keeps it until it asks again.
   */
  static void change(Context context, String state) {
    boolean was = PlayServices.installed();
    PlayServices.set(PlayServices.State.parse(state));
    sync(context);
    boolean is = PlayServices.installed();
    String action =
        was == is
            ? Intent.ACTION_PACKAGE_CHANGED
            : is ? Intent.ACTION_PACKAGE_ADDED : Intent.ACTION_PACKAGE_REMOVED;
    Intent intent = new Intent(action, Uri.fromParts("package", PlayServices.GMS_PACKAGE, null));
    if (was && is) intent.putExtra(Intent.EXTRA_REPLACING, true);
    context.sendBroadcast(intent);
  }

  /** The {@code playServices} command's reply: the state and what the checks report. */
  static JSONObject describe() throws JSONException {
    JSONObject out = new JSONObject();
    out.put("state", PlayServices.state().id);
    out.put("status", PlayServices.status(0));
    out.put("installed", PlayServices.installed());
    if (PlayServices.installed()) {
      out.put("versionCode", PlayServices.apkVersion());
      out.put("versionName", PlayServices.versionName());
      out.put("enabled", PlayServices.enabled());
    }
    out.put("states", PlayServices.State.ids());
    return out;
  }

  private static IntentFilter marketFilter() {
    return SystemApps.filter(
        new String[] {Intent.ACTION_VIEW},
        new String[] {Intent.CATEGORY_BROWSABLE},
        new String[] {"market"},
        new String[] {});
  }

  private static PackageInfo info(String name, long versionCode, String versionName, boolean on) {
    PackageInfo info = new PackageInfo();
    info.packageName = name;
    info.versionName = versionName;
    info.setLongVersionCode(versionCode);
    ApplicationInfo app = new ApplicationInfo();
    app.packageName = name;
    app.name = name;
    app.enabled = on;
    app.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
    info.applicationInfo = app;
    return info;
  }

  /** Play services' downloadable fonts provider, as {@code FontsContract} looks it up. */
  static final String FONTS_AUTHORITY = "com.google.android.gms.fonts";

  /**
   * Play services' release signing certificate: the {@code com_google_android_gms_fonts_certs_prod}
   * every app requesting downloadable fonts embeds (its {@code font_certs.xml}), which {@code
   * FontsContract} compares against the provider package's signatures.
   */
  private static final String GMS_CERTIFICATE =
          "MIIEQzCCAyugAwIBAgIJAMLgh0ZkSjCNMA0GCSqGSIb3DQEBBAUAMHQxCzAJBgNVBAYTAlVTMRMwEQYD"
              + "VQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1Nb3VudGFpbiBWaWV3MRQwEgYDVQQKEwtHb29nbGUgSW5j"
              + "LjEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDAeFw0wODA4MjEyMzEzMzRaFw0zNjAx"
              + "MDcyMzEzMzRaMHQxCzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1Nb3Vu"
              + "dGFpbiBWaWV3MRQwEgYDVQQKEwtHb29nbGUgSW5jLjEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMH"
              + "QW5kcm9pZDCCASAwDQYJKoZIhvcNAQEBBQADggENADCCAQgCggEBAKtWLgDYO6IIrgqWbxJOKdoR8qtW"
              + "0I9Y4sypEwPpt1TTcvZApxsdyxMJZ2JORland2qSGT2y5b+3JKkedxiLDmpHpDsz2WCbdxgxRczfey5Y"
              + "ZnTJ4VZbH0xqWVW/8lGmPav5xVwnIiJS6HXk+BVKZF+JcWjAsb/GEuq/eFdpuzSqeYTcfi6idkyugwfY"
              + "wXFU1+5fZKUaRKYCwkkFQVfcAs1fXA5V+++FGfvjJ/CxURaSxaBvGdGDhfXE28LWuT9ozCl5xw4Yq5OG"
              + "azvV24mZVSoOO0yZ31j7kYvtwYK6NeADwbSxDdJEqO4k//0zOHKrUiGYXtqw/A0LFFtqoZKFjnkCAQOj"
              + "gdkwgdYwHQYDVR0OBBYEFMd9jMIhF1Ylmn/Tgt9r45jk14alMIGmBgNVHSMEgZ4wgZuAFMd9jMIhF1Yl"
              + "mn/Tgt9r45jk14aloXikdjB0MQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UE"
              + "BxMNTW91bnRhaW4gVmlldzEUMBIGA1UEChMLR29vZ2xlIEluYy4xEDAOBgNVBAsTB0FuZHJvaWQxEDAO"
              + "BgNVBAMTB0FuZHJvaWSCCQDC4IdGZEowjTAMBgNVHRMEBTADAQH/MA0GCSqGSIb3DQEBBAUAA4IBAQBt"
              + "0lLO74UwLDYKqs6Tm8/yzKkEu116FmH4rkaymUIE0P9KaMftGlMexFlaYjzmB2OxZyl6euNXEsQH8gjw"
              + "yxCUKRJNexBiGcCEyj6z+a1fuHHvkiaai+KL8W1EyNmgjmyy8AW7P+LLlkR+ho5zEHatRbM/YAnqGcFh"
              + "5iZBqpknHf1SKMXFh4dd239FJ1jWYfbMDMy3NS5CTMQ2XFI1MvcyUTdZPErjQfTbQe3aDQsQcafEQPD+"
              + "nqActifKZ0Np0IS9L9kR/wbNvyz6ENwPiTrjV2KRkEjH78ZMcUQXg0L3BYHJ3lc69Vs5Ddf9uUGGMYld"
              + "X3WfMBEmh/9iFBDAaTCK";

  /**
   * Play services as a device has it for downloadable fonts: the {@link #FONTS_AUTHORITY}
   * provider, signed with {@link #GMS_CERTIFICATE}. {@code FontsContract} resolves a font
   * request's provider through the package manager and checks its certificates before it asks
   * the content resolver, so without them a request failed with {@code
   * FAIL_REASON_PROVIDER_NOT_FOUND} even where a test serves the fonts from a {@code
   * MockContentResolver} (AndroidX's {@code DownloadableTypefaceMockHelper}). The provider is
   * {@link PlayServicesFontsProvider}, which serves the host's Google Fonts cache, if it keeps one:
   * a font it can't have still falls back, as offline.
   */
  private static PackageInfo withFontsProvider(PackageInfo info) {
    ProviderInfo provider = new ProviderInfo();
    provider.authority = FONTS_AUTHORITY;
    provider.name = PlayServicesFontsProvider.class.getName();
    provider.packageName = info.packageName;
    provider.exported = true;
    provider.enabled = true;
    provider.applicationInfo = info.applicationInfo;
    info.providers = new ProviderInfo[] {provider};
    // Registered as an instance, so a lookup by authority never loads it by name.
    PlayServicesFontsProvider fonts = new PlayServicesFontsProvider();
    fonts.attachInfo(RuntimeEnvironment.getApplication(), provider);
    ShadowContentResolver.registerProviderInternal(FONTS_AUTHORITY, fonts);
    info.signatures = new Signature[] {new Signature(Base64.decode(GMS_CERTIFICATE, 0))};
    return info;
  }

  private PlayServicesPackages() {}
}
