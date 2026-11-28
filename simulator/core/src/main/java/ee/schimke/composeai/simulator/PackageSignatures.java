package ee.schimke.composeai.simulator;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowSigningInfo;

/**
 * An installed package's signing certificates, as a device's {@code PackageManager} reports them:
 * {@code PackageInfo.signatures} ({@code GET_SIGNATURES}) and {@code signingInfo} ({@code
 * GET_SIGNING_CERTIFICATES}) hold the certificates {@link ApkSigners} reads from the APK, so an app
 * that checks its own signature (NewPipe, a licence check, a {@code signature}-level permission's
 * peer) finds its real one. Robolectric's parse of an APK collects none.
 *
 * <p>{@code SimulatorShadowPackageManager} answers {@code hasSigningCertificate} and {@code
 * checkSignatures} (by package and by uid) with {@link #hasCertificate} and {@link #compare}.
 *
 * <p>Runs inside the sandbox.
 */
public final class PackageSignatures {

  /** {@code PackageManager.CERT_INPUT_RAW_X509}. */
  static final int CERT_INPUT_RAW_X509 = 0;

  /** {@code PackageManager.CERT_INPUT_SHA256}. */
  static final int CERT_INPUT_SHA256 = 1;

  /** The APK the app was loaded from, set by {@link ApkAppLoader}. */
  static final String APK_PROPERTY = "composeai.simulator.apk";

  /**
   * Before {@code Application.onCreate()}: the app's own package gets its APK's certificates (the
   * APK {@link ApkAppLoader} loaded, else the application's {@code sourceDir}).
   */
  public static void installApp(Context app) {
    String apk = System.getProperty(APK_PROPERTY);
    if (apk == null || apk.isEmpty()) apk = app.getApplicationInfo().sourceDir;
    ApkSigners.Signing signing = install(app, app.getPackageName(), apk);
    if (signing != null) {
      System.err.println(
          "signing: "
              + app.getPackageName()
              + " "
              + signing.scheme
              + " SHA-256 "
              + ApkSigners.sha256(signing.signers.get(0))
              + (signing.history.isEmpty() ? "" : " (" + signing.history.size() + " in lineage)"));
    }
  }

  /**
   * Gives the installed {@code packageName} the certificates of {@code apk} (the APK it was parsed
   * from), or the unsigned stand-in when the APK has none or is not a file. Returns them, or null
   * when the package is not installed.
   */
  public static ApkSigners.Signing install(Context context, String packageName, String apk) {
    if (packageName == null) return null;
    ShadowPackageManager manager = Shadow.extract(context.getPackageManager());
    PackageInfo info = manager.getInternalMutablePackageInfo(packageName);
    if (info == null) return null;
    ApkSigners.Signing signing =
        apk != null && !apk.isEmpty() && Files.isRegularFile(Path.of(apk))
            ? ApkSigners.readOrUnsigned(Path.of(apk), Build.VERSION.SDK_INT)
            : ApkSigners.unsigned();
    apply(info, signing);
    return signing;
  }

  /**
   * Gives the installed system {@code packageName} (one the simulator seeds without an APK, such
   * as {@code android}) the platform key's stand-in, unless it already has a certificate.
   */
  public static void installPlatform(Context context, String packageName) {
    ShadowPackageManager manager = Shadow.extract(context.getPackageManager());
    PackageInfo info = manager.getInternalMutablePackageInfo(packageName);
    if (info == null || (info.signatures != null && info.signatures.length > 0)) return;
    apply(info, ApkSigners.platform());
  }

  /** Sets {@code info}'s signatures and signing info to {@code signing}'s, as a device does. */
  static void apply(PackageInfo info, ApkSigners.Signing signing) {
    Signature[] signers = signatures(signing.signers);
    Signature[] history = signing.history.isEmpty() ? null : signatures(signing.history);
    // GET_SIGNATURES: with key rotation, the oldest certificate of the lineage, so an app that
    // pinned its original key keeps matching (PackageInfoUtils); otherwise the signers.
    info.signatures = history != null ? new Signature[] {history[0]} : signers;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      SigningInfo signingInfo = Shadow.newInstanceOf(SigningInfo.class);
      ShadowSigningInfo shadow = Shadow.extract(signingInfo);
      shadow.setSignatures(signers);
      shadow.setPastSigningCertificates(history);
      info.signingInfo = signingInfo;
    }
  }

  /**
   * {@code PackageManager.hasSigningCertificate}: whether {@code certificate} (DER bytes, or their
   * SHA-256 for {@link #CERT_INPUT_SHA256}) is the package's signer or in its rotation history. As
   * {@code SigningDetails.hasCertificate} does, a package signed by more than one signer matches
   * none of them.
   */
  public static boolean hasCertificate(PackageInfo info, byte[] certificate, int type) {
    if (info == null || certificate == null) return false;
    if (type != CERT_INPUT_RAW_X509 && type != CERT_INPUT_SHA256) {
      throw new IllegalArgumentException("Unknown certificate input type " + type);
    }
    for (Signature signature : certificates(info)) {
      byte[] candidate = signature.toByteArray();
      if (type == CERT_INPUT_SHA256) candidate = sha256(candidate);
      if (Arrays.equals(candidate, certificate)) return true;
    }
    return false;
  }

  /**
   * {@code checkSignatures} for two packages' infos, as {@code PackageManagerService} compares
   * them: the current signers, as a set; and when they differ and either package has rotated its
   * key, the oldest certificate of each lineage, so a package that kept the original key still
   * matches one that rotated from it.
   */
  public static int compare(PackageInfo first, PackageInfo second) {
    if (first == null || second == null) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
    Signature[] a = currentSigners(first);
    Signature[] b = currentSigners(second);
    if (a == null) {
      return b == null
          ? PackageManager.SIGNATURE_NEITHER_SIGNED
          : PackageManager.SIGNATURE_FIRST_NOT_SIGNED;
    }
    if (b == null) return PackageManager.SIGNATURE_SECOND_NOT_SIGNED;
    if (sameSet(a, b)) return PackageManager.SIGNATURE_MATCH;
    Signature[] pastA = pastSigners(first);
    Signature[] pastB = pastSigners(second);
    if (pastA == null && pastB == null) return PackageManager.SIGNATURE_NO_MATCH;
    Signature[] oldestA = pastA != null ? new Signature[] {pastA[0]} : a;
    Signature[] oldestB = pastB != null ? new Signature[] {pastB[0]} : b;
    return sameSet(oldestA, oldestB)
        ? PackageManager.SIGNATURE_MATCH
        : PackageManager.SIGNATURE_NO_MATCH;
  }

  private static boolean sameSet(Signature[] a, Signature[] b) {
    return new HashSet<>(Arrays.asList(a)).equals(new HashSet<>(Arrays.asList(b)));
  }

  private static Signature[] currentSigners(PackageInfo info) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
      Signature[] signers = info.signingInfo.getApkContentsSigners();
      if (signers != null && signers.length > 0) return signers;
    }
    return info.signatures != null && info.signatures.length > 0 ? info.signatures : null;
  }

  /** The rotation lineage, oldest first, or null without one. */
  private static Signature[] pastSigners(PackageInfo info) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P
        || info.signingInfo == null
        || !info.signingInfo.hasPastSigningCertificates()) {
      return null;
    }
    Signature[] history = info.signingInfo.getSigningCertificateHistory();
    return history != null && history.length > 0 ? history : null;
  }

  /** The certificates {@code hasSigningCertificate} accepts: the lone signer and its lineage. */
  private static List<Signature> certificates(PackageInfo info) {
    List<Signature> all = new ArrayList<>();
    Signature[] signers = currentSigners(info);
    if (signers == null || signers.length != 1) return all;
    all.add(signers[0]);
    addAll(all, pastSigners(info));
    return all;
  }

  private static void addAll(List<Signature> into, Signature[] signatures) {
    if (signatures != null) into.addAll(Arrays.asList(signatures));
  }

  private static Signature[] signatures(List<byte[]> certificates) {
    Signature[] signatures = new Signature[certificates.size()];
    for (int i = 0; i < signatures.length; i++) signatures[i] = new Signature(certificates.get(i));
    return signatures;
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private PackageSignatures() {}
}
