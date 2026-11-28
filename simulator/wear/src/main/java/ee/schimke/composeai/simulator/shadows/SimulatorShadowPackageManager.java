package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.DevicePeers;
import ee.schimke.composeai.simulator.PackageSignatures;
import ee.schimke.composeai.simulator.WffWatchFaces;
import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.ComponentName;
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
}
