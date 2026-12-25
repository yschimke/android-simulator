package ee.schimke.composeai.simulator.apksim.play.gms;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import java.util.Base64;
import java.util.List;

/** The packages the clients look for before they bind anything: Play services and the Play Store, signed as Google's. */
public final class GmsPackages {
  public static final String GMS = "com.google.android.gms";
  public static final String PLAY_STORE = "com.android.vending";

  /** The public certificate Google's apps are signed with, which the clients compare. */
  private static final String CERTIFICATE =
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

  private GmsPackages() {}

  /** Makes both packages known, one of them with {@code service}, which answers {@code action}. */
  public static void install(Application app, ComponentName service, String action) {
    PackageInfo gms = known(app, GMS, "26.48.32 (260800-1038320082)", 264_832_038L);
    ServiceInfo info = new ServiceInfo();
    info.packageName = service.getPackageName();
    info.name = service.getClassName();
    boolean play = PLAY_STORE.equals(service.getPackageName());
    PackageInfo store = known(app, PLAY_STORE, "55.0.19-34", 85_501_940L);
    info.applicationInfo = (play ? store : gms).applicationInfo;
    info.exported = true;
    info.enabled = true;
    ResolveInfo resolved = new ResolveInfo();
    resolved.serviceInfo = info;
    resolved.filter = new IntentFilter(action);
    PlayServices.context().addPackage(gms, List.of(), play ? List.of() : List.of(resolved));
    PlayServices.context().addPackage(store, List.of(), play ? List.of(resolved) : List.of());
  }

  /** Makes known, for a client that looks first, that Play services has an activity for {@code action}. */
  public static void installActivity(Application app, String name, String action) {
    PackageInfo gms = known(app, GMS, "", 0);  // installed already, with a version
    ActivityInfo info = new ActivityInfo();
    info.packageName = GMS;
    info.name = name;
    info.applicationInfo = gms.applicationInfo;
    info.exported = true;
    info.enabled = true;
    ResolveInfo resolved = new ResolveInfo();
    resolved.activityInfo = info;
    resolved.filter = new IntentFilter(action);
    resolved.filter.addCategory(Intent.CATEGORY_DEFAULT);
    PlayServices.context().addPackage(gms, List.of(resolved), List.of());
  }

  /** Says that Play services, once installed here, holds {@code permission}. */
  public static void grant(Application app, String permission) {
    PackageInfo gms = known(app, GMS, "", 0);
    gms.requestedPermissions = new String[] {permission};
    gms.requestedPermissionsFlags = new int[] {PackageInfo.REQUESTED_PERMISSION_GRANTED};
    PlayServices.context().addPackage(gms, List.of(), List.of());
  }

  /** Gives Play services, once installed here, {@code provider}. */
  static void installProvider(Application app, ProviderInfo provider) {
    PackageInfo gms = known(app, GMS, "", 0);
    gms.providers = new ProviderInfo[] {provider};
    PlayServices.context().addPackage(gms, List.of(), List.of());
  }

  /** The data folder of {@code name}, which is not there: a client may read its settings, and crashes without a path. */
  public static String dataDir(Application by, String name) {
    return new java.io.File(by.getDataDir().getParentFile(), name).getPath();
  }

  private static PackageInfo known(Application by, String name, String version, long versionCode) {
    PackageInfo p = new PackageInfo();
    p.packageName = name;
    p.versionName = version;
    p.setLongVersionCode(versionCode);
    p.signatures = new Signature[] {new Signature(Base64.getDecoder().decode(CERTIFICATE))};
    ApplicationInfo app = new ApplicationInfo();
    app.packageName = name;
    app.name = name;
    app.enabled = true;
    app.dataDir = dataDir(by, name);
    app.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
    p.applicationInfo = app;
    return p;
  }
}
