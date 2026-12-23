package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.DevicePeers;
import ee.schimke.composeai.simulator.HelperInstrumentations;
import ee.schimke.composeai.simulator.PackageSignatures;
import ee.schimke.composeai.simulator.WffWatchFaces;
import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.ComponentName;
import android.content.pm.InstrumentationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowApplicationPackageManager;

/**
 * Extends Robolectric's {@code ApplicationPackageManager} shadow to serve manifest {@code
 * <property>} tags indexed by {@link WffWatchFaces} (Robolectric 4.17's {@code getProperty} throws
 * {@code NameNotFoundException("unsupported")}, which prevents {@code DeclarativeWatchFaceRuntime}
 * from reading {@code com.google.wear.watchface.format.version}), and another app's strings, which
 * only its own process has, as it told them ({@link DevicePeers#text}).
 *
 * <p>Also answers {@code hasSigningCertificate}, which Robolectric leaves to a package manager
 * service it does not have, and {@code checkSignatures}, which it answers with a match for any two
 * uids and without the key-rotation fallback, from the certificates {@link PackageSignatures} gave
 * each package.
 */
@Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
public class SimulatorShadowPackageManager extends ShadowApplicationPackageManager {

  @Implementation(minSdk = Build.VERSION_CODES.S)
  @Override
  protected @ClassName("android.content.pm.PackageManager$Property") Object getProperty(
      String propertyName, String packageName) throws PackageManager.NameNotFoundException {
    Object property = WffWatchFaces.findProperty(packageName, "", propertyName);
    if (property != null) return property;
    throw new PackageManager.NameNotFoundException(propertyName);
  }

  @Implementation(minSdk = Build.VERSION_CODES.S)
  @Override
  protected @ClassName("android.content.pm.PackageManager$Property") Object getProperty(
      String propertyName, ComponentName componentName)
      throws PackageManager.NameNotFoundException {
    Object property =
        WffWatchFaces.findProperty(
            componentName.getPackageName(), componentName.getClassName(), propertyName);
    if (property != null) return property;
    throw new PackageManager.NameNotFoundException(propertyName);
  }

  @Implementation
  @Override
  protected CharSequence getText(String packageName, int resId, ApplicationInfo appInfo) {
    CharSequence told = DevicePeers.text(packageName, resId);
    return told != null ? told : super.getText(packageName, resId, appInfo);
  }

  @Implementation(minSdk = Build.VERSION_CODES.P)
  protected boolean hasSigningCertificate(String packageName, byte[] certificate, int type) {
    return PackageSignatures.hasCertificate(signed(packageName), certificate, type);
  }

  @Implementation(minSdk = Build.VERSION_CODES.P)
  protected boolean hasSigningCertificate(int uid, byte[] certificate, int type) {
    return PackageSignatures.hasCertificate(signed(packageOf(uid)), certificate, type);
  }

  @Implementation
  @Override
  protected int checkSignatures(String pkg1, String pkg2) {
    return PackageSignatures.compare(signed(pkg1), signed(pkg2));
  }

  @Implementation
  @Override
  protected int checkSignatures(int uid1, int uid2) {
    return PackageSignatures.compare(signed(packageOf(uid1)), signed(packageOf(uid2)));
  }

  /**
   * The package whose signature stands for {@code uid}. Packages that share a uid on a device
   * share a signing key, so any one does. Robolectric gives every package it installs this
   * process's uid, the app's and each {@code --install}ed peer's alike: that uid is the app's.
   */
  private String packageOf(int uid) {
    if (uid == Process.myUid()) {
      Application app = RuntimeEnvironment.getApplication();
      if (app != null) return app.getPackageName();
    }
    String[] packages = getPackagesForUid(uid);
    return packages == null || packages.length == 0 ? null : packages[0];
  }

  private PackageInfo signed(String packageName) {
    if (packageName == null) return null;
    try {
      return getPackageInfo(
          packageName, PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES);
    } catch (PackageManager.NameNotFoundException e) {
      return null;
    }
  }

  /** A helper's own {@code <instrumentation>}, where Robolectric answers null for every one. */
  @Implementation
  @Override
  protected InstrumentationInfo getInstrumentationInfo(ComponentName component, int flags)
      throws PackageManager.NameNotFoundException {
    InstrumentationInfo info = HelperInstrumentations.declared(component);
    if (info == null) throw new PackageManager.NameNotFoundException(String.valueOf(component));
    return info;
  }

  @Implementation
  @Override
  protected java.util.List<InstrumentationInfo> queryInstrumentation(String target, int flags) {
    return HelperInstrumentations.declaredFor(target);
  }

  // -----------------------------------------------------------------------------------------------
  // Package visibility (PackageVisibility): another app the app's <queries> does not name is hidden.

  private static PackageManager.NameNotFoundException hidden(String packageName) {
    return new PackageManager.NameNotFoundException(packageName);
  }

  @Implementation
  @Override
  protected android.content.pm.PackageInfo getPackageInfo(String packageName, int flags)
      throws PackageManager.NameNotFoundException {
    if (ee.schimke.composeai.simulator.PackageVisibility.hidden(packageName)) {
      throw hidden(packageName);
    }
    return super.getPackageInfo(packageName, flags);
  }

  @Implementation(minSdk = Build.VERSION_CODES.TIRAMISU)
  @Override
  protected android.content.pm.PackageInfo getPackageInfo(
      String packageName,
      @ClassName("android.content.pm.PackageManager$PackageInfoFlags") Object flags)
      throws PackageManager.NameNotFoundException {
    if (ee.schimke.composeai.simulator.PackageVisibility.hidden(packageName)) {
      throw hidden(packageName);
    }
    return super.getPackageInfo(packageName, flags);
  }

  /**
   * {@code getActivityInfo(ComponentName, ComponentInfoFlags)} (API 33), which Robolectric leaves to
   * the real {@code IPackageManager} (it throws): as the {@code int} flags form. A credential
   * provider's activity (KeePassDX's) asks for its own.
   */
  @Implementation(minSdk = Build.VERSION_CODES.TIRAMISU)
  protected android.content.pm.ActivityInfo getActivityInfo(
      android.content.ComponentName component,
      @ClassName("android.content.pm.PackageManager$ComponentInfoFlags") Object flags)
      throws PackageManager.NameNotFoundException {
    return getActivityInfo(component, (int) componentFlags(flags));
  }

  /** {@code getProviderInfo(ComponentName, ComponentInfoFlags)} (API 33): as the int flags form. */
  @Implementation(minSdk = Build.VERSION_CODES.TIRAMISU)
  protected android.content.pm.ProviderInfo getProviderInfo(
      android.content.ComponentName component,
      @ClassName("android.content.pm.PackageManager$ComponentInfoFlags") Object flags)
      throws PackageManager.NameNotFoundException {
    return getProviderInfo(component, (int) componentFlags(flags));
  }

  private static long componentFlags(Object flags) {
    try {
      return (long) flags.getClass().getMethod("getValue").invoke(flags);
    } catch (ReflectiveOperationException e) {
      return 0;
    }
  }

  @Implementation
  @Override
  protected ApplicationInfo getApplicationInfo(String packageName, int flags)
      throws PackageManager.NameNotFoundException {
    ApplicationInfo helper = HelperInstrumentations.application(packageName);
    if (helper != null) return helper;
    if (ee.schimke.composeai.simulator.PackageVisibility.hidden(packageName)) {
      throw hidden(packageName);
    }
    return super.getApplicationInfo(packageName, flags);
  }

  @Implementation(minSdk = Build.VERSION_CODES.TIRAMISU)
  @Override
  protected ApplicationInfo getApplicationInfo(
      String packageName,
      @ClassName("android.content.pm.PackageManager$ApplicationInfoFlags") Object flags)
      throws PackageManager.NameNotFoundException {
    ApplicationInfo helper = HelperInstrumentations.application(packageName);
    if (helper != null) return helper;
    if (ee.schimke.composeai.simulator.PackageVisibility.hidden(packageName)) {
      throw hidden(packageName);
    }
    return super.getApplicationInfo(packageName, flags);
  }

  @Implementation
  @Override
  public java.util.List<android.content.pm.PackageInfo> getInstalledPackages(int flags) {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "PackageManager.getInstalledPackages",
        "installed_apps",
        "App info and performance",
        "flags=" + flags);
    java.util.List<android.content.pm.PackageInfo> all = super.getInstalledPackages(flags);
    all.removeIf(p -> ee.schimke.composeai.simulator.PackageVisibility.hidden(p.packageName));
    return all;
  }

  @Implementation
  @Override
  protected java.util.List<ApplicationInfo> getInstalledApplications(int flags) {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "PackageManager.getInstalledApplications",
        "installed_apps",
        "App info and performance",
        "flags=" + flags);
    java.util.List<ApplicationInfo> all = super.getInstalledApplications(flags);
    all.removeIf(a -> ee.schimke.composeai.simulator.PackageVisibility.hidden(a.packageName));
    return all;
  }

  @Implementation
  @Override
  protected java.util.List<android.content.pm.ResolveInfo> queryIntentActivities(
      android.content.Intent intent, int flags) {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "PackageManager.queryIntentActivities",
        "installed_apps",
        "App info and performance",
        intent != null ? intent.getAction() : null);
    return ee.schimke.composeai.simulator.PackageVisibility.filter(
        super.queryIntentActivities(intent, flags));
  }

  @Implementation
  @Override
  protected java.util.List<android.content.pm.ResolveInfo> queryIntentServices(
      android.content.Intent intent, int flags) {
    return ee.schimke.composeai.simulator.PackageVisibility.filter(
        super.queryIntentServices(intent, flags));
  }

  @Implementation
  @Override
  protected java.util.List<android.content.pm.ResolveInfo> queryBroadcastReceivers(
      android.content.Intent intent, int flags) {
    return ee.schimke.composeai.simulator.PackageVisibility.filter(
        super.queryBroadcastReceivers(intent, flags));
  }

  @Implementation
  @Override
  protected java.util.List<android.content.pm.ResolveInfo> queryIntentContentProviders(
      android.content.Intent intent, int flags) {
    return ee.schimke.composeai.simulator.PackageVisibility.filter(
        super.queryIntentContentProviders(intent, flags));
  }

  @Implementation
  @Override
  protected android.content.pm.ResolveInfo resolveActivity(android.content.Intent intent, int flags) {
    android.content.pm.ResolveInfo info = super.resolveActivity(intent, flags);
    return ee.schimke.composeai.simulator.PackageVisibility.hidden(
            ee.schimke.composeai.simulator.PackageVisibility.packageOf(info))
        ? null
        : info;
  }

  @Implementation
  @Override
  protected android.content.pm.ResolveInfo resolveService(android.content.Intent intent, int flags) {
    android.content.pm.ResolveInfo info = super.resolveService(intent, flags);
    return ee.schimke.composeai.simulator.PackageVisibility.hidden(
            ee.schimke.composeai.simulator.PackageVisibility.packageOf(info))
        ? null
        : info;
  }

  @Implementation
  @Override
  protected android.content.pm.ProviderInfo resolveContentProvider(String authority, int flags) {
    android.content.pm.ProviderInfo info = super.resolveContentProvider(authority, flags);
    return info != null && ee.schimke.composeai.simulator.PackageVisibility.hidden(info.packageName)
        ? null
        : info;
  }
}
