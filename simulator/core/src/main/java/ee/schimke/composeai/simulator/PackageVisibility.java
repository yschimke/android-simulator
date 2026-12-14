package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.RuntimeEnvironment;

/**
 * Package visibility (API 30+) between the device's apps: an app that targets API 30 or later sees
 * another app through {@code PackageManager} only when its manifest's {@code <queries>} names it
 * (its package, an intent one of its components handles, or one of its providers' authorities), it
 * holds {@code QUERY_ALL_PACKAGES}, or the other app has called into it (started or bound its
 * service, called its provider, asked one of its activities for a result). Otherwise {@code
 * getPackageInfo} throws {@code NameNotFoundException} and the queries and lists leave it out, as
 * on a device. The platform's packages and the app's own are always visible, and so is everything
 * to the simulator itself: only calls from the app's code, its libraries' included, are filtered.
 */
public final class PackageVisibility {

  private static final Set<String> interacted = ConcurrentHashMap.newKeySet();

  /** Set while this class asks the package manager itself, which sees every app. */
  private static final ThreadLocal<Boolean> checking = ThreadLocal.withInitial(() -> false);

  private static volatile boolean loaded;
  private static final Set<String> packages = new HashSet<>();
  private static final List<Intent> intents = new ArrayList<>();
  private static final Set<String> authorities = new HashSet<>();

  private PackageVisibility() {}

  /** [address] (an app, or one of its processes) called into this app: it sees it from now on. */
  static void interacted(String address) {
    String pkg = AppProcesses.packageOf(address);
    if (pkg != null) interacted.add(pkg);
  }

  /** Whether [pkg] is hidden from this call: another app this app's code may not see. */
  public static boolean hidden(String pkg) {
    return hidden(pkg, true);
  }

  /**
   * Whether [pkg] is hidden from this app, whoever asks: for what the simulator answers on the
   * app's behalf, such as MediaStore's {@code OWNER_PACKAGE_NAME}.
   */
  static boolean hiddenFromApp(String pkg) {
    return hidden(pkg, false);
  }

  private static boolean hidden(String pkg, boolean simulatorSeesAll) {
    if (pkg == null || !DeviceBus.enabled() || checking.get() || !DevicePeers.isPeer(pkg)) {
      return false;
    }
    Application app = RuntimeEnvironment.getApplication();
    if (app == null || pkg.equals(app.getPackageName())) return false;
    // The APK's own target, which startup code (Application.onCreate, a provider's onCreate) runs
    // before Robolectric sets on the ApplicationInfo.
    if (Permissions.targetSdk(app) < 30) return false;
    if (interacted.contains(pkg)) return false;
    if (simulatorSeesAll && calledBySimulator()) return false;
    if (app.checkSelfPermission("android.permission.QUERY_ALL_PACKAGES")
        == PackageManager.PERMISSION_GRANTED) {
      return false;
    }
    if (checking.get()) return false;
    checking.set(true);
    try {
      load(app);
      return !packages.contains(pkg) && !queried(app, pkg);
    } finally {
      checking.set(false);
    }
  }

  /** [infos] without the packages [hidden] hides from this call. */
  public static List<ResolveInfo> filter(List<ResolveInfo> infos) {
    if (infos == null || infos.isEmpty() || !DeviceBus.enabled()) return infos;
    List<ResolveInfo> out = new ArrayList<>(infos.size());
    for (ResolveInfo info : infos) {
      if (!hidden(packageOf(info))) out.add(info);
    }
    return out;
  }

  /** [info]'s package; null when it names none. */
  public static String packageOf(ResolveInfo info) {
    if (info == null) return null;
    if (info.activityInfo != null) return info.activityInfo.packageName;
    if (info.serviceInfo != null) return info.serviceInfo.packageName;
    if (info.providerInfo != null) return info.providerInfo.packageName;
    return info.resolvePackageName;
  }

  /** Whether one of [pkg]'s components answers this app's {@code <queries>} intents or providers. */
  private static boolean queried(Application app, String pkg) {
    PackageManager pm = app.getPackageManager();
    PackageInfo info;
    try {
      info = pm.getPackageInfo(pkg, PackageManager.GET_PROVIDERS);
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
    if (info.providers != null) {
      for (ProviderInfo provider : info.providers) {
        if (provider.authority == null) continue;
        for (String authority : provider.authority.split(";")) {
          if (authorities.contains(authority)) return true;
        }
      }
    }
    for (Intent intent : intents) {
      Intent targeted = new Intent(intent).setPackage(pkg);
      if (!pm.queryIntentActivities(targeted, 0).isEmpty()
          || !pm.queryIntentServices(targeted, 0).isEmpty()
          || !pm.queryBroadcastReceivers(targeted, 0).isEmpty()) {
        return true;
      }
    }
    return false;
  }

  /** The app's {@code <queries>}, from its APK's manifest. */
  private static synchronized void load(Application app) {
    if (loaded) return;
    loaded = true;
    String apk = System.getProperty(PackageSignatures.APK_PROPERTY);
    if (apk == null || apk.isEmpty()) apk = app.getApplicationInfo().sourceDir;
    if (apk == null) return;
    ManifestQueries queries = ManifestQueries.of(new java.io.File(apk));
    packages.addAll(queries.packages);
    intents.addAll(queries.intents);
    authorities.addAll(queries.authorities);
  }

  /**
   * Whether the package manager call under way is the simulator's own (its navigation, its system
   * UI, a call between apps it relays), which sees every app: the first frame that is neither the
   * platform's, Robolectric's nor the JDK's is the simulator's rather than the app's.
   */
  private static boolean calledBySimulator() {
    return StackWalker.getInstance()
        .walk(
            frames ->
                frames
                    .map(StackWalker.StackFrame::getClassName)
                    .filter(name -> !platform(name))
                    .findFirst()
                    .map(name -> name.startsWith("ee.schimke.composeai."))
                    .orElse(true));
  }

  private static boolean platform(String name) {
    return name.equals(PackageVisibility.class.getName())
        || name.startsWith("ee.schimke.composeai.simulator.shadows.")
        || name.startsWith("java.")
        || name.startsWith("jdk.")
        || name.startsWith("sun.")
        || name.startsWith("android.")
        || name.startsWith("com.android.")
        || name.startsWith("org.robolectric.")
        || name.startsWith("dalvik.")
        || name.startsWith("libcore.");
  }
}
