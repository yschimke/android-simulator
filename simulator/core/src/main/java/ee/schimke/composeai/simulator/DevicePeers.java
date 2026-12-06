package ee.schimke.composeai.simulator;

import android.app.Application;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowEnvironment;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowPackageParser;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The other apps installed on the device ({@link DeviceBus#PEERS_PROPERTY}), in this app's {@code
 * PackageManager}: each APK's manifest parsed as the system parses it at install, with its
 * activities, services, receivers and providers and their intent filters, so {@code
 * getPackageInfo}, {@code queryIntentServices} and package visibility find them as on a device.
 * Their code runs in their own simulators; this one only knows their manifests.
 */
public final class DevicePeers {

  /** The packages installed, in launch order. */
  private static final List<String> packages = new ArrayList<>();

  /**
   * The host directory that is the device's shared storage ({@code /sdcard}), the same for each of
   * its apps; unset for an app alone on its device.
   */
  static final String SDCARD_PROPERTY = "composeai.simulator.device.sdcard";

  /**
   * Before anything opens a file: the device's apps share its {@code /sdcard}, as they do on a
   * device. Each app's own external directories ({@code Android/data/<package>}) are under it.
   */
  static void shareStorage() {
    String sdcard = System.getProperty(SDCARD_PROPERTY);
    if (sdcard == null || sdcard.isEmpty()) return;
    Path root = Path.of(sdcard);
    try {
      java.nio.file.Files.createDirectories(root);
    } catch (java.io.IOException e) {
      System.err.println("device: cannot create " + root + ": " + e);
      return;
    }
    ShadowEnvironment.setExternalStorageDirectory(root);
    // getExternalStoragePublicDirectory (Download/, Pictures/, ...) reads its own root.
    ShadowEnvironment.setExternalStoragePublicDirectory(root);
  }

  /** Before {@code Application.onCreate()}. */
  static void install(Application app) {
    String peers = System.getProperty(DeviceBus.PEERS_PROPERTY);
    // An app of several processes alone on its device still needs one uid across them.
    if ((peers == null || peers.isEmpty()) && !AppProcesses.multi()) return;
    if (peers == null) peers = "";
    ShadowPackageManager manager = Shadow.extract(app.getPackageManager());
    // Each APK once, whoever passed it twice.
    for (String path : new java.util.LinkedHashSet<>(java.util.List.of(peers.split(File.pathSeparator)))) {
      if (path.isEmpty()) continue;
      try {
        // PackageParser.Package is hidden: reached by reflection, as ApkAppLoader parses the app.
        Object parsed =
            ReflectionHelpers.callStaticMethod(
                ShadowPackageParser.class,
                "callParsePackage",
                ClassParameter.from(Path.class, Path.of(path)));
        ReflectionHelpers.callInstanceMethod(
            manager,
            "addPackageInternal",
            ClassParameter.from(parsed.getClass(), parsed));
        String packageName = ReflectionHelpers.getField(parsed, "packageName");
        PackageSignatures.install(app, packageName, path);
        if (!packages.contains(packageName)) packages.add(packageName);
      } catch (RuntimeException e) {
        System.err.println("device: cannot install " + path + ": " + e);
      }
    }
    assignUids(app, manager);
    reviewPeerPermissions(app);
  }

  /**
   * The install-time grants of permissions the other apps declare, made before their manifests were
   * known, reviewed as a device grants them: one another app declares {@code dangerous} is a runtime
   * permission, not granted until asked for; one it declares {@code signature} is granted only to an
   * app signed with the same key as the declaring app.
   */
  private static void reviewPeerPermissions(Application app) {
    android.content.pm.PackageManager pm = app.getPackageManager();
    String[] requested;
    try {
      requested =
          pm.getPackageInfo(app.getPackageName(), android.content.pm.PackageManager.GET_PERMISSIONS)
              .requestedPermissions;
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return;
    }
    if (requested == null) return;
    org.robolectric.shadows.ShadowApplication shadowApp = Shadow.extract(app);
    for (String name : requested) {
      android.content.pm.PermissionInfo info;
      try {
        info = pm.getPermissionInfo(name, 0);
      } catch (android.content.pm.PackageManager.NameNotFoundException e) {
        continue;
      }
      if (info.packageName == null || !isPeer(info.packageName)) continue;
      int protection = info.getProtection();
      boolean deny =
          protection == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
              || (protection == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE
                  && pm.checkSignatures(app.getPackageName(), info.packageName)
                      != android.content.pm.PackageManager.SIGNATURE_MATCH);
      if (deny) shadowApp.denyPermissions(name);
    }
  }

  /**
   * Gives each of the device's apps the uid every one of its simulators knows it by, as the system
   * gives each package one: {@code Process.myUid()} in an app is the {@code Binder.getCallingUid()}
   * the others see it call with, and {@code getPackageUid} / {@code getPackagesForUid} agree in
   * every app. Robolectric picks each simulator's uid at random. Derived from the package names
   * alone (a collision takes the next free uid, in the names' order), so each simulator works out
   * the same uids from the same packages.
   */
  private static void assignUids(Application app, ShadowPackageManager manager) {
    String self = app.getPackageName();
    java.util.TreeSet<String> all = new java.util.TreeSet<>(packages);
    all.add(self);
    java.util.Map<String, android.content.pm.PackageInfo> infos =
        ReflectionHelpers.getStaticField(ShadowPackageManager.class, "packageInfos");
    java.util.Map<Integer, String[]> packagesForUid =
        ReflectionHelpers.getStaticField(ShadowPackageManager.class, "packagesForUid");
    java.util.Map<Integer, String> namesForUid =
        ReflectionHelpers.getStaticField(ShadowPackageManager.class, "namesForUid");
    java.util.Set<Integer> taken = new java.util.HashSet<>();
    for (String pkg : all) {
      int uid = uidFor(pkg);
      while (!taken.add(uid)) uid = uid + 1 > LAST_UID ? FIRST_UID : uid + 1;
      android.content.pm.PackageInfo info = infos.get(pkg);
      if (info != null && info.applicationInfo != null) {
        int old = info.applicationInfo.uid;
        String[] holders = packagesForUid.get(old);
        if (holders != null && holders.length == 1 && pkg.equals(holders[0])) {
          packagesForUid.remove(old);
          namesForUid.remove(old);
        }
        info.applicationInfo.uid = uid;
      }
      manager.setPackagesForUid(uid, pkg);
      manager.setNameForUid(uid, pkg);
      if (pkg.equals(self)) {
        java.util.Set<String> granted = grantedTo(android.os.Process.myUid());
        org.robolectric.shadows.ShadowProcess.setUid(uid);
        app.getApplicationInfo().uid = uid;
        // Robolectric keeps each grant by the uid it was made to: the app's own go with it.
        org.robolectric.shadows.ShadowApplication shadowApp = Shadow.extract(app);
        shadowApp.grantPermissions(granted.toArray(new String[0]));
      }
    }
  }

  /** The permissions granted to [uid], as Robolectric's instrumentation keeps them. */
  private static java.util.Set<String> grantedTo(int uid) {
    java.util.Set<String> names = new java.util.HashSet<>();
    try {
      Object instrumentation =
          Shadow.extract(org.robolectric.shadows.ShadowInstrumentation.getInstrumentation());
      java.util.Map<Object, java.util.Set<String>> granted =
          ReflectionHelpers.getField(instrumentation, "grantedPermissionsMap");
      for (java.util.Map.Entry<Object, java.util.Set<String>> e : granted.entrySet()) {
        int keyUid = ReflectionHelpers.callInstanceMethod(e.getKey(), "uid");
        if (keyUid == uid) names.addAll(e.getValue());
      }
    } catch (RuntimeException e) {
      System.err.println("device: cannot read the granted permissions: " + e);
    }
    return names;
  }

  private static final int FIRST_UID = android.os.Process.FIRST_APPLICATION_UID;
  private static final int LAST_UID = FIRST_UID + 8999;

  /** [pkg]'s uid before collisions: one of the application uids, from its name. */
  static int uidFor(String pkg) {
    return FIRST_UID + Math.floorMod(pkg.hashCode(), LAST_UID - FIRST_UID + 1);
  }

  /**
   * Another app's strings by package and resource id, as it told them: its label and its launcher
   * activities' labels, which only its own resources hold. {@code PackageManager.getText} answers
   * from these, so {@code loadLabel} on its components reads as on a device.
   */
  private static final java.util.Map<String, java.util.Map<Integer, CharSequence>> texts =
      new java.util.concurrent.ConcurrentHashMap<>();

  static void putText(String packageName, int resId, CharSequence text) {
    if (resId == 0 || text == null) return;
    texts.computeIfAbsent(packageName, k -> new java.util.concurrent.ConcurrentHashMap<>())
        .put(resId, text);
  }

  /** Another app's string [resId], as it told it; null when it has not. */
  public static CharSequence text(String packageName, int resId) {
    java.util.Map<Integer, CharSequence> own = texts.get(packageName);
    return own == null ? null : own.get(resId);
  }

  /**
   * Refuses, as the system does with a {@code SecurityException}, [who]'s start of another app's
   * activity that is not exported, or whose {@code android:permission} [who]'s app does not hold.
   * Called as the app calls {@code startActivity}, so the exception reaches the caller.
   */
  public static void checkActivityStart(android.content.Context who, android.content.Intent intent) {
    if (who == null || intent == null || packages.isEmpty()) return;
    android.content.ComponentName component = intent.getComponent();
    if (component == null || !isPeer(component.getPackageName())) return;
    if (component.getPackageName().equals(who.getPackageName())) return;
    android.content.pm.ActivityInfo info;
    try {
      info = who.getPackageManager().getActivityInfo(component, 0);
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return; // Not in its manifest: the start fails as it would have.
    }
    if (!info.exported) {
      throw new SecurityException(
          "Permission Denial: starting "
              + intent
              + " from "
              + who.getPackageName()
              + " not exported from "
              + info.packageName);
    }
    if (info.permission != null
        && who.checkSelfPermission(info.permission)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException(
          "Permission Denial: starting "
              + intent
              + " from "
              + who.getPackageName()
              + " requires "
              + info.permission);
    }
  }

  /** [pkg]'s uid, as [app]'s package manager knows the device's apps; its own when unknown. */
  static int uidOf(Application app, String pkg) {
    // The world's calls back into the app are system_server's.
    if (WorldServices.SYSTEM.equals(pkg)) return android.os.Process.SYSTEM_UID;
    try {
      // One of an app's processes (`<package>:remote`) has the app's uid.
      return app.getPackageManager().getPackageUid(AppProcesses.packageOf(pkg), 0);
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return android.os.Process.myUid();
    }
  }

  /**
   * Runs [call] as the binder runs another app's call into this one: {@code
   * Binder.getCallingUid()} is [from]'s uid meanwhile, on this thread alone (calls run concurrently
   * on binder threads), so the framework's own checks of the caller ({@code
   * ContentProvider.getCallingPackage()}'s {@code checkPackage}) pass as on a device.
   */
  static <T> T asCaller(Application app, String from, java.util.concurrent.Callable<T> call)
      throws Exception {
    int uid = uidOf(app, from);
    org.robolectric.shadows.ShadowBinder.CallingIdentity before =
        org.robolectric.shadows.ShadowBinder.setCallingIdentityForCurrentThread(
            org.robolectric.shadows.ShadowBinder.CallingIdentity.newBuilder()
                .setUid(uid)
                .setPid(DeviceBus.pidOf(from))
                .setUserHandle(android.os.UserHandle.getUserHandleForUid(uid))
                .build());
    try {
      return call.call();
    } finally {
      org.robolectric.shadows.ShadowBinder.setCallingIdentityForCurrentThread(before);
    }
  }

  public static boolean isPeer(String packageName) {
    return packages.contains(packageName);
  }

  static List<String> packages() {
    return new ArrayList<>(packages);
  }

  private DevicePeers() {}
}
