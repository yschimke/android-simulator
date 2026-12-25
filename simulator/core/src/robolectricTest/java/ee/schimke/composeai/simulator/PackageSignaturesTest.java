package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class PackageSignaturesTest {

  private static final byte[] OLD = ApkSigners.unsigned().signers.get(0);
  private static final byte[] NEW = ApkSigners.platform().signers.get(0);
  // Signature compares bytes; it never parses them.
  private static final byte[] OTHER = {1, 2, 3};

  @Test
  public void aSingleSignerFillsSignaturesAndSigningInfo() {
    PackageInfo info = new PackageInfo();
    PackageSignatures.apply(info, signing(List.of(OLD), List.of()));

    assertArrayEquals(OLD, info.signatures[0].toByteArray());
    assertEquals(1, info.signingInfo.getApkContentsSigners().length);
    assertArrayEquals(OLD, info.signingInfo.getApkContentsSigners()[0].toByteArray());
    assertFalse(info.signingInfo.hasMultipleSigners());
    assertFalse(info.signingInfo.hasPastSigningCertificates());
    assertArrayEquals(OLD, info.signingInfo.getSigningCertificateHistory()[0].toByteArray());
  }

  @Test
  public void aRotatedKeyReportsTheOriginalToGetSignaturesAndTheLineageToSigningInfo() {
    PackageInfo info = new PackageInfo();
    PackageSignatures.apply(info, signing(List.of(NEW), List.of(OLD, NEW)));

    // GET_SIGNATURES keeps the original key, as PackageInfoUtils reports it.
    assertEquals(1, info.signatures.length);
    assertArrayEquals(OLD, info.signatures[0].toByteArray());
    assertArrayEquals(NEW, info.signingInfo.getApkContentsSigners()[0].toByteArray());
    assertTrue(info.signingInfo.hasPastSigningCertificates());
    Signature[] history = info.signingInfo.getSigningCertificateHistory();
    assertEquals(2, history.length);
    assertArrayEquals(OLD, history[0].toByteArray());
    assertArrayEquals(NEW, history[1].toByteArray());
  }

  @Test
  public void multipleSignersHaveNoHistory() {
    PackageInfo info = new PackageInfo();
    PackageSignatures.apply(info, signing(List.of(OLD, NEW), List.of()));
    assertEquals(2, info.signatures.length);
    assertTrue(info.signingInfo.hasMultipleSigners());
    assertNull(info.signingInfo.getSigningCertificateHistory());
  }

  @Test
  public void hasCertificateMatchesRawAndSha256IncludingPastCertificates() throws Exception {
    PackageInfo info = new PackageInfo();
    PackageSignatures.apply(info, signing(List.of(NEW), List.of(OLD, NEW)));

    assertTrue(PackageSignatures.hasCertificate(info, NEW, PackageManager.CERT_INPUT_RAW_X509));
    assertTrue(PackageSignatures.hasCertificate(info, OLD, PackageManager.CERT_INPUT_RAW_X509));
    assertTrue(
        PackageSignatures.hasCertificate(info, sha256(NEW), PackageManager.CERT_INPUT_SHA256));
    assertFalse(PackageSignatures.hasCertificate(info, NEW, PackageManager.CERT_INPUT_SHA256));

    PackageInfo plain = new PackageInfo();
    PackageSignatures.apply(plain, signing(List.of(OLD), List.of()));
    assertFalse(PackageSignatures.hasCertificate(plain, NEW, PackageManager.CERT_INPUT_RAW_X509));
    assertFalse(PackageSignatures.hasCertificate(null, NEW, PackageManager.CERT_INPUT_RAW_X509));
  }

  @Test
  public void aMultiSignedPackageMatchesNoSingleCertificate() throws Exception {
    PackageInfo info = new PackageInfo();
    PackageSignatures.apply(info, signing(List.of(OLD, NEW), List.of()));
    assertFalse(PackageSignatures.hasCertificate(info, OLD, PackageManager.CERT_INPUT_RAW_X509));
    assertFalse(
        PackageSignatures.hasCertificate(info, sha256(NEW), PackageManager.CERT_INPUT_SHA256));
  }

  @Test
  public void compareFallsBackToTheOriginalKeyAfterRotation() {
    PackageInfo rotated = new PackageInfo();
    PackageSignatures.apply(rotated, signing(List.of(NEW), List.of(OLD, NEW)));
    PackageInfo original = new PackageInfo();
    PackageSignatures.apply(original, signing(List.of(OLD), List.of()));
    PackageInfo unrelated = new PackageInfo();
    PackageSignatures.apply(unrelated, signing(List.of(OTHER), List.of()));

    assertEquals(PackageManager.SIGNATURE_MATCH, PackageSignatures.compare(rotated, original));
    assertEquals(PackageManager.SIGNATURE_MATCH, PackageSignatures.compare(original, rotated));
    assertEquals(PackageManager.SIGNATURE_NO_MATCH, PackageSignatures.compare(rotated, unrelated));
  }

  @Test
  public void compareFollowsCheckSignatures() {
    PackageInfo a = new PackageInfo();
    PackageSignatures.apply(a, signing(List.of(OLD), List.of()));
    PackageInfo b = new PackageInfo();
    PackageSignatures.apply(b, signing(List.of(OLD), List.of()));
    PackageInfo c = new PackageInfo();
    PackageSignatures.apply(c, signing(List.of(NEW), List.of()));

    assertEquals(PackageManager.SIGNATURE_MATCH, PackageSignatures.compare(a, b));
    assertEquals(PackageManager.SIGNATURE_NO_MATCH, PackageSignatures.compare(a, c));
    assertEquals(
        PackageManager.SIGNATURE_FIRST_NOT_SIGNED, PackageSignatures.compare(new PackageInfo(), a));
    assertEquals(PackageManager.SIGNATURE_UNKNOWN_PACKAGE, PackageSignatures.compare(a, null));
  }

  @Test
  public void installedPackagesReportTheirCertificatesThroughThePackageManager() throws Exception {
    PackageManager pm = RuntimeEnvironment.getApplication().getPackageManager();
    ShadowPackageManager shadow = Shadow.extract(pm);
    shadow.installPackage(packageInfo("com.example.signed"));
    shadow.installPackage(packageInfo("android"));

    PackageSignatures.install(
        RuntimeEnvironment.getApplication(), "com.example.signed", "/does/not/exist.apk");
    PackageSignatures.installPlatform(RuntimeEnvironment.getApplication(), "android");

    PackageInfo app = pm.getPackageInfo("com.example.signed", PackageManager.GET_SIGNATURES);
    assertArrayEquals(OLD, app.signatures[0].toByteArray());
    PackageInfo platform =
        pm.getPackageInfo("android", PackageManager.GET_SIGNING_CERTIFICATES);
    assertArrayEquals(NEW, platform.signingInfo.getApkContentsSigners()[0].toByteArray());
    assertEquals(
        PackageManager.SIGNATURE_NO_MATCH, pm.checkSignatures("com.example.signed", "android"));
  }

  private static PackageInfo packageInfo(String name) {
    PackageInfo info = new PackageInfo();
    info.packageName = name;
    info.applicationInfo = new ApplicationInfo();
    info.applicationInfo.packageName = name;
    return info;
  }

  private static ApkSigners.Signing signing(List<byte[]> signers, List<byte[]> history) {
    return new ApkSigners.Signing("test", new ArrayList<>(signers), new ArrayList<>(history));
  }

  private static byte[] sha256(byte[] bytes) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }
}
