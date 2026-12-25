package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowPackageManager;
import java.security.MessageDigest;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * {@code hasSigningCertificate} and {@code checkSignatures(int, int)} through {@link
 * SimulatorShadowPackageManager}, from the certificates {@link PackageSignatures} installs.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = SimulatorShadowPackageManager.class)
public class PackageSigningShadowTest {

  private static final byte[] UNSIGNED =
      Base64.getDecoder().decode(ApkSigners.UNSIGNED_CERTIFICATE_BASE64);
  private static final byte[] PLATFORM =
      Base64.getDecoder().decode(ApkSigners.PLATFORM_CERTIFICATE_BASE64);

  @Test
  public void hasSigningCertificateByPackageAndUid() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    PackageManager pm = app.getPackageManager();
    install(app, "com.example.app", 10123);
    PackageSignatures.install(app, "com.example.app", null);

    assertTrue(
        pm.hasSigningCertificate(
            "com.example.app", UNSIGNED, PackageManager.CERT_INPUT_RAW_X509));
    assertTrue(
        pm.hasSigningCertificate(
            "com.example.app",
            MessageDigest.getInstance("SHA-256").digest(UNSIGNED),
            PackageManager.CERT_INPUT_SHA256));
    assertFalse(
        pm.hasSigningCertificate(
            "com.example.app", PLATFORM, PackageManager.CERT_INPUT_RAW_X509));
    assertFalse(
        pm.hasSigningCertificate("com.example.none", UNSIGNED, PackageManager.CERT_INPUT_RAW_X509));
    assertTrue(pm.hasSigningCertificate(10123, UNSIGNED, PackageManager.CERT_INPUT_RAW_X509));
    assertFalse(pm.hasSigningCertificate(10999, UNSIGNED, PackageManager.CERT_INPUT_RAW_X509));
  }

  @Test
  public void checkSignaturesByUidComparesTheirPackages() {
    Application app = RuntimeEnvironment.getApplication();
    PackageManager pm = app.getPackageManager();
    install(app, "com.example.one", 10201);
    install(app, "com.example.two", 10202);
    install(app, "com.example.system", 10203);
    PackageSignatures.install(app, "com.example.one", null);
    PackageSignatures.install(app, "com.example.two", null);
    PackageSignatures.installPlatform(app, "com.example.system");

    assertEquals(PackageManager.SIGNATURE_MATCH, pm.checkSignatures(10201, 10202));
    assertEquals(PackageManager.SIGNATURE_NO_MATCH, pm.checkSignatures(10201, 10203));
    assertEquals(PackageManager.SIGNATURE_UNKNOWN_PACKAGE, pm.checkSignatures(10201, 10999));
    assertEquals(
        PackageManager.SIGNATURE_NO_MATCH,
        pm.checkSignatures("com.example.one", "com.example.system"));
  }

  @Test
  public void thisProcesssUidIsTheAppsNotAPeersSharingIt() {
    Application app = RuntimeEnvironment.getApplication();
    PackageManager pm = app.getPackageManager();
    // Robolectric installs an --install'ed peer under this process's uid too.
    install(app, "com.example.peer", Process.myUid());
    PackageSignatures.install(app, app.getPackageName(), null);
    PackageSignatures.installPlatform(app, "com.example.peer");

    assertTrue(
        pm.hasSigningCertificate(Process.myUid(), UNSIGNED, PackageManager.CERT_INPUT_RAW_X509));
    assertFalse(
        pm.hasSigningCertificate(Process.myUid(), PLATFORM, PackageManager.CERT_INPUT_RAW_X509));
    assertEquals(
        PackageManager.SIGNATURE_MATCH, pm.checkSignatures(Process.myUid(), Process.myUid()));
  }

  private static void install(Application app, String name, int uid) {
    PackageInfo info = new PackageInfo();
    info.packageName = name;
    info.applicationInfo = new ApplicationInfo();
    info.applicationInfo.packageName = name;
    info.applicationInfo.uid = uid;
    ShadowPackageManager shadow = Shadow.extract(app.getPackageManager());
    shadow.installPackage(info);
  }
}
