package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.android.apksig.ApkSigner;
import com.android.apksig.SigningCertificateLineage;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** APKs signed by apksig, as the build tools sign them, read back by {@link ApkSigners}. */
public class ApkSignersTest {

  @ClassRule public static final TemporaryFolder tmp = new TemporaryFolder();

  private static Key oldKey;
  private static Key newKey;

  private record Key(PrivateKey privateKey, X509Certificate certificate) {
    ApkSigner.SignerConfig signerConfig(String name) {
      return new ApkSigner.SignerConfig.Builder(name, privateKey, List.of(certificate)).build();
    }

    SigningCertificateLineage.SignerConfig lineageConfig() {
      return new SigningCertificateLineage.SignerConfig.Builder(privateKey, certificate).build();
    }

    byte[] der() throws Exception {
      return certificate.getEncoded();
    }
  }

  @BeforeClass
  public static void keys() throws Exception {
    oldKey = key("old");
    newKey = key("new");
  }

  @Test
  public void readsTheV3SignerOfADefaultSignedApk() throws Exception {
    Path apk = sign(List.of(oldKey.signerConfig("old")), null, true, true, true);
    ApkSigners.Signing signing = ApkSigners.read(apk, 36);
    assertEquals("v3", signing.scheme);
    assertEquals(1, signing.signers.size());
    assertArrayEquals(oldKey.der(), signing.signers.get(0));
    assertTrue(signing.history.isEmpty());
  }

  @Test
  public void readsAV2OnlyApk() throws Exception {
    Path apk = sign(List.of(oldKey.signerConfig("old")), null, false, true, false);
    ApkSigners.Signing signing = ApkSigners.read(apk, 36);
    assertEquals("v2", signing.scheme);
    assertArrayEquals(oldKey.der(), signing.signers.get(0));
  }

  @Test
  public void readsEveryV2SignerOfAMultiSignedApk() throws Exception {
    Path apk =
        sign(
            List.of(oldKey.signerConfig("old"), newKey.signerConfig("new")),
            null,
            false,
            true,
            false);
    ApkSigners.Signing signing = ApkSigners.read(apk, 36);
    assertEquals("v2", signing.scheme);
    assertEquals(2, signing.signers.size());
    assertArrayEquals(oldKey.der(), signing.signers.get(0));
    assertArrayEquals(newKey.der(), signing.signers.get(1));
  }

  @Test
  public void fallsBackToTheV1JarSignature() throws Exception {
    Path apk = sign(List.of(oldKey.signerConfig("old")), null, true, false, false);
    ApkSigners.Signing signing = ApkSigners.read(apk, 36);
    assertEquals("v1", signing.scheme);
    assertArrayEquals(oldKey.der(), signing.signers.get(0));
  }

  @Test
  public void aRotatedKeyIsTheCurrentSignerWithItsLineage() throws Exception {
    SigningCertificateLineage lineage =
        new SigningCertificateLineage.Builder(oldKey.lineageConfig(), newKey.lineageConfig())
            .build();
    Path apk =
        sign(
            List.of(oldKey.signerConfig("old"), newKey.signerConfig("new")),
            lineage,
            true,
            true,
            true);

    // apksig targets rotation at Android 13 (v3.1); a device of that SDK or newer reads the new
    // key and the lineage from old to new.
    ApkSigners.Signing current = ApkSigners.read(apk, 36);
    assertEquals("v3.1", current.scheme);
    assertArrayEquals(newKey.der(), current.signers.get(0));
    assertEquals(2, current.history.size());
    assertArrayEquals(oldKey.der(), current.history.get(0));
    assertArrayEquals(newKey.der(), current.history.get(1));

    // An older one still sees the original key, from the v3 block.
    ApkSigners.Signing older = ApkSigners.read(apk, 30);
    assertEquals("v3", older.scheme);
    assertArrayEquals(oldKey.der(), older.signers.get(0));
  }

  @Test
  public void anUnsignedApkHasTheStandInCertificate() throws Exception {
    Path apk = unsignedApk();
    assertNull(ApkSigners.read(apk, 36));
    ApkSigners.Signing signing = ApkSigners.readOrUnsigned(apk, 36);
    assertEquals("unsigned", signing.scheme);
    X509Certificate cert = x509(signing.signers.get(0));
    assertEquals("CN=Android Simulator Unsigned APK", cert.getSubjectX500Principal().getName());
  }

  @Test
  public void aMissingApkIsUnsignedRatherThanAnError() {
    ApkSigners.Signing signing =
        ApkSigners.readOrUnsigned(tmp.getRoot().toPath().resolve("missing.apk"), 36);
    assertEquals("unsigned", signing.scheme);
  }

  @Test
  public void standInCertificatesParseAndDiffer() throws Exception {
    X509Certificate platform = x509(ApkSigners.platform().signers.get(0));
    X509Certificate unsigned = x509(ApkSigners.unsigned().signers.get(0));
    assertEquals("CN=Android Simulator Platform", platform.getSubjectX500Principal().getName());
    assertTrue(!platform.equals(unsigned));
  }

  @Test
  public void sha256IsTheDigestApksignerPrints() {
    byte[] der = Base64.getDecoder().decode(ApkSigners.UNSIGNED_CERTIFICATE_BASE64);
    assertEquals(
        "70cc7ba3def2ca90e0ab06957f55ca6b9020c126c8799dce079f7d33adee78e2", ApkSigners.sha256(der));
  }

  private static Path sign(
      List<ApkSigner.SignerConfig> signers,
      SigningCertificateLineage lineage,
      boolean v1,
      boolean v2,
      boolean v3)
      throws Exception {
    Path in = unsignedApk();
    File out = tmp.newFile();
    ApkSigner.Builder builder =
        new ApkSigner.Builder(signers)
            .setInputApk(in.toFile())
            .setOutputApk(out)
            .setMinSdkVersion(24)
            .setV1SigningEnabled(v1)
            .setV2SigningEnabled(v2)
            .setV3SigningEnabled(v3)
            .setV4SigningEnabled(false);
    if (lineage != null) builder.setSigningCertificateLineage(lineage);
    builder.build().sign();
    return out.toPath();
  }

  private static Path unsignedApk() throws IOException {
    File file = tmp.newFile();
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
      zip.putNextEntry(new ZipEntry("AndroidManifest.xml"));
      zip.write("not parsed".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
      zip.putNextEntry(new ZipEntry("classes.dex"));
      zip.write(new byte[64]);
      zip.closeEntry();
    }
    return file.toPath();
  }

  /** A fresh RSA key and self-signed certificate, from the JDK's keytool. */
  private static Key key(String name) throws Exception {
    Path store = tmp.getRoot().toPath().resolve(name + ".p12");
    String keytool =
        Path.of(System.getProperty("java.home"), "bin", "keytool").toAbsolutePath().toString();
    Process process =
        new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias",
                name,
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "3650",
                "-dname",
                "CN=" + name,
                "-keystore",
                store.toString(),
                "-storetype",
                "PKCS12",
                "-storepass",
                "android",
                "-keypass",
                "android")
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (process.waitFor() != 0) throw new IllegalStateException("keytool failed: " + output);
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (InputStream in = new FileInputStream(store.toFile())) {
      keyStore.load(in, "android".toCharArray());
    }
    return new Key(
        (PrivateKey) keyStore.getKey(name, "android".toCharArray()),
        (X509Certificate) keyStore.getCertificate(name));
  }

  private static X509Certificate x509(byte[] der) throws Exception {
    return (X509Certificate)
        CertificateFactory.getInstance("X.509")
            .generateCertificate(new java.io.ByteArrayInputStream(der));
  }
}
