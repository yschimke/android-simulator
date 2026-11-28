package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.PackageSignatures;
import ee.schimke.composeai.simulator.WffWatchFaces;
import android.content.ComponentName;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowApplicationPackageManager;

/**
 * Extends Robolectric's {@code ApplicationPackageManager} shadow to serve manifest {@code
 * <property>} tags indexed by {@link WffWatchFaces} (Robolectric 4.17's {@code getProperty} throws
 * {@code NameNotFoundException("unsupported")}, which prevents {@code DeclarativeWatchFaceRuntime}
 * from reading {@code com.google.wear.watchface.format.version}).
 *
 * <p>Also answers {@code hasSigningCertificate}, which Robolectric leaves to a package manager
 * service it does not have, and {@code checkSignatures(int, int)}, which it answers with a match
 * for any two uids, from the certificates {@link PackageSignatures} gave each package.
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

  @Implementation(minSdk = Build.VERSION_CODES.P)
  protected boolean hasSigningCertificate(String packageName, byte[] certificate, int type) {
    return PackageSignatures.hasCertificate(signed(packageName), certificate, type);
  }

  @Implementation(minSdk = Build.VERSION_CODES.P)
  protected boolean hasSigningCertificate(int uid, byte[] certificate, int type) {
    String[] packages = getPackagesForUid(uid);
    if (packages == null) return false;
    for (String packageName : packages) {
      if (PackageSignatures.hasCertificate(signed(packageName), certificate, type)) return true;
    }
    return false;
  }

  @Implementation
  @Override
  protected int checkSignatures(int uid1, int uid2) {
    String[] first = getPackagesForUid(uid1);
    String[] second = getPackagesForUid(uid2);
    if (first == null || first.length == 0 || second == null || second.length == 0) {
      return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
    }
    // Packages sharing a uid share a signature on a device; the first stands for them all.
    return PackageSignatures.compare(signed(first[0]), signed(second[0]));
  }

  private PackageInfo signed(String packageName) {
    try {
      return getPackageInfo(
          packageName, PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES);
    } catch (PackageManager.NameNotFoundException e) {
      return null;
    }
  }
}
