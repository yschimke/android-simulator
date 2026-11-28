package ee.schimke.composeai.simulator;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The certificates an APK is signed with, read as the platform's {@code ApkSignatureVerifier}
 * collects them at install: from the APK Signing Block's v3.1, v3 or v2 scheme, else from the v1
 * JAR signature's {@code META-INF/*.RSA|DSA|EC}. Only the certificates are read; nothing is
 * verified (the simulator runs the APK it was handed, signed or not).
 *
 * <p>A v3 or v3.1 signer is chosen as a device of the simulated SDK chooses it (the one whose
 * {@code minSdk..maxSdk} covers it), and its proof-of-rotation lineage, if any, is the package's
 * signing-certificate history.
 *
 * <p>Plain Java: no Android types, so it runs in the host's tests as well as the sandbox.
 */
public final class ApkSigners {

  /** The certificates of a package: the current signers, and the rotation history if any. */
  public static final class Signing {
    /**
     * {@code v3.1}, {@code v3}, {@code v2} or {@code v1}; {@code unsigned} or {@code platform} for
     * the stand-ins.
     */
    public final String scheme;

    /** DER-encoded X.509 certificates of the current signers: one, unless multi-signed. */
    public final List<byte[]> signers;

    /**
     * DER-encoded X.509 certificates of the v3 proof-of-rotation lineage, oldest first and ending
     * with the current signer; empty without key rotation.
     */
    public final List<byte[]> history;

    Signing(String scheme, List<byte[]> signers, List<byte[]> history) {
      this.scheme = scheme;
      this.signers = Collections.unmodifiableList(signers);
      this.history = Collections.unmodifiableList(history);
    }
  }

  // APK Signing Block, from the platform's ApkSigningBlockUtils.
  private static final long APK_SIG_BLOCK_MAGIC_LO = 0x20676953204b5041L; // "APK Sig "
  private static final long APK_SIG_BLOCK_MAGIC_HI = 0x3234206b636f6c42L; // "Block 42"
  private static final int V2_BLOCK_ID = 0x7109871a;
  private static final int V3_BLOCK_ID = 0xf05368c0;
  private static final int V31_BLOCK_ID = 0x1b93ad61;
  private static final int PROOF_OF_ROTATION_ATTR_ID = 0x3ba06f8c;

  private static final int EOCD_SIZE = 22;
  private static final int EOCD_SIGNATURE = 0x06054b50;

  /**
   * The certificate that stands in for an unsigned APK's: a fixed self-signed {@code CN=Android
   * Simulator Unsigned APK}. A device refuses to install an unsigned APK; the simulator runs it,
   * and an app that reads its own signature then finds this one, the same on every run, rather
   * than none.
   */
  static final String UNSIGNED_CERTIFICATE_BASE64 =
      "MIIC9zCCAd+gAwIBAgIIFM0neuAWQZswDQYJKoZIhvcNAQELBQAwKTEnMCUGA1UEAxMeQW5kcm9pZCBTaW11"
          + "bGF0b3IgVW5zaWduZWQgQVBLMCAXDTI2MDEwMTE1NDg0NFoYDzIxMjUxMjA4MTU0ODQ0WjApMScwJQYDVQQD"
          + "Ex5BbmRyb2lkIFNpbXVsYXRvciBVbnNpZ25lZCBBUEswggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIB"
          + "AQDapW3apJ4RSRE7E7g0UIkLpLk3f12MrQBtVRdD0Tq4+3MylUP9Pkxzn5z7nlN2OIX0CXhGShyXJqV8JB6W"
          + "O6bfWo/uy72+CSEpn0cHvkVnszB68DkQH49jaEQ5vb76v2jvXgPp0FMX5HPk/jPsobb9megn5ndTnYWfhEbR"
          + "Idl9H89aRt6ITs/xPmNu6ME709HAngPIpLYlhKHFpwSxxgxa4PF9C1n8R/yIovJ2BAXgfHi2DAYxOmALYSNf"
          + "LkD2v1GqjhRtEQhuMV9DaOjjrD7NJ1cjAiu5sXHerbJhbazHZNZTzDl4OiwHD2vPU32z7+HAOFgnR5MWWwJt"
          + "cDYVtgv7AgMBAAGjITAfMB0GA1UdDgQWBBQ0fJXCTcBb9Jc4zr3DP3drXkg0HjANBgkqhkiG9w0BAQsFAAOC"
          + "AQEAanc1+xHvRi+N2hFg7fPgHo0qMmX+Zn5Y+LfCWdBYr0kupzn5X7ZzaiQNdlr/bJHuRYgk/kGs8io7ffgF"
          + "HBjMV1c9xl4eQGZ34yXn6Keyt694HAdh0p9RaxaUeYfXixwabZGe+EzcnxvLfKYO+25pnPQxaGLWbMeUNgrv"
          + "a/16HywsyGycGAWwsa9xewEuM/Z1EL0/Yj5NG7GyoWWD5fqJBCoDllMWxlvhqtrSRt3JZFrbuYUJj6l/zygw"
          + "sRCyWlk1+s5KZ/TXkR88sqrrMT0uPI7JIKeCTiL/z3HVycrfvArsHqX4+2Bg+hDYQmmLezfDk8ukjuZ44vKd"
          + "ekhIUa84SA==";

  /**
   * The platform key's stand-in: a fixed self-signed {@code CN=Android Simulator Platform}, the
   * certificate of the {@code android} package and the other system packages the simulator
   * seeds, which a device signs with its platform key. A media session's {@code PackageValidator}
   * (NewPipe) reads it to recognise system callers.
   */
  static final String PLATFORM_CERTIFICATE_BASE64 =
      "MIIC8DCCAdigAwIBAgIJAITYpuPXPW3LMA0GCSqGSIb3DQEBCwUAMCUxIzAhBgNVBAMTGkFuZHJvaWQgU2lt"
          + "dWxhdG9yIFBsYXRmb3JtMCAXDTI2MDEwMTE1NTk0NFoYDzIxMjUxMjA4MTU1OTQ0WjAlMSMwIQYDVQQDExpB"
          + "bmRyb2lkIFNpbXVsYXRvciBQbGF0Zm9ybTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAK3aLo3H"
          + "TyKmZpWcr+ugkhC5w4NLyFS5hAD8hc0wW2FZUVf9sPFhugbZlL98d8nNGilWhNxuMCwyxEzwvZzC3Ovys9PE"
          + "9YBQ0VQt7j4y8cUNxNh1WcdFy4Bi49duztrawqLe0iZr+U43otB49u+VEaLUktg2Xp3kmbaLCNadVs1WO8VY"
          + "/pfk+CZm3N4QPeTK7EpvhIJWv4wCsemck3rKm5esRJuS/nnCeSGgbKDpQUEGLcjWc7LNsNAgTHCd/labO5sl"
          + "QFhDLab3rmfaQt4/XYK8WtKKDN9zlJb2K8DfKHETY74wjvWBf/tkwzbGiJi1zVgrAi02iqkO0qiAmXrQE8sC"
          + "AwEAAaMhMB8wHQYDVR0OBBYEFASyzCeeiJ8y1yvcTIRPP0cyBlG6MA0GCSqGSIb3DQEBCwUAA4IBAQAiZLVT"
          + "rih4ltk36dyVuUfdDBNum1bL+2UYsUp4oNGkPaJo9psh2twmMZbWRT3CBEAueULdv/cyNp48e3y5X6l+8QAa"
          + "HeM9V2ipPoPzIp8Tez+snon9e2u6LsFVRjCsCysoAG1/ALEwVh9RKSUJH9lhWi40iHO5nXJiqwq0TOXprB+S"
          + "/skxfdeWRpsB/CYQ7rI9xN9yGP31OP8QVrHR0N3gAvNRBjKE7T51ZrBOcNkjHoLsVlGvDc7YloOdtSPCiWyw"
          + "VlIErO4FE4/0ODPj23aEDCpHdGHIGuCBwBYFHEpDXk+cyPXUPx0I+daNBeWhksvZRxLI5sP4moNngGDqKMpv";

  /** The platform key's stand-in ({@link #PLATFORM_CERTIFICATE_BASE64}). */
  public static Signing platform() {
    List<byte[]> signer = new ArrayList<>();
    signer.add(Base64.getDecoder().decode(PLATFORM_CERTIFICATE_BASE64));
    return new Signing("platform", signer, new ArrayList<>());
  }

  /** The stand-in for an unsigned APK ({@link #UNSIGNED_CERTIFICATE_BASE64}). */
  public static Signing unsigned() {
    List<byte[]> signer = new ArrayList<>();
    signer.add(Base64.getDecoder().decode(UNSIGNED_CERTIFICATE_BASE64));
    return new Signing("unsigned", signer, new ArrayList<>());
  }

  /**
   * The APK's signing certificates as a device of {@code sdk} reads them, or {@link #unsigned()}
   * when it has none (or cannot be read).
   */
  public static Signing readOrUnsigned(Path apk, int sdk) {
    try {
      Signing signing = read(apk, sdk);
      if (signing != null) return signing;
    } catch (IOException | RuntimeException e) {
      System.err.println("signing: cannot read the certificates of " + apk + ": " + e);
    }
    return unsigned();
  }

  /**
   * The APK's signing certificates as a device of {@code sdk} reads them, or null when the APK has
   * no signature in any scheme.
   */
  public static Signing read(Path apk, int sdk) throws IOException {
    ByteBuffer pairs = signingBlockPairs(apk);
    if (pairs != null) {
      ByteBuffer v31 = null;
      ByteBuffer v3 = null;
      ByteBuffer v2 = null;
      while (pairs.remaining() >= 8) {
        long length = pairs.getLong();
        if (length < 4 || length > pairs.remaining()) break;
        int id = pairs.getInt();
        ByteBuffer value = slice(pairs, (int) length - 4);
        if (id == V31_BLOCK_ID) v31 = value;
        else if (id == V3_BLOCK_ID) v3 = value;
        else if (id == V2_BLOCK_ID) v2 = value;
      }
      Signing signing = null;
      if (v31 != null) signing = v3Signer(v31, sdk, "v3.1");
      if (signing == null && v3 != null) signing = v3Signer(v3, sdk, "v3");
      if (signing == null && v2 != null) signing = v2Signers(v2);
      if (signing != null) return signing;
    }
    return v1Signers(apk);
  }

  /** The ID-value pairs of the APK Signing Block, or null when the APK has none. */
  private static ByteBuffer signingBlockPairs(Path apk) throws IOException {
    try (FileChannel channel = FileChannel.open(apk, StandardOpenOption.READ)) {
      long size = channel.size();
      if (size < EOCD_SIZE) return null;
      int tailSize = (int) Math.min(size, EOCD_SIZE + 0xffff);
      ByteBuffer tail = read(channel, size - tailSize, tailSize);
      int eocd = -1;
      for (int i = tailSize - EOCD_SIZE; i >= 0; i--) {
        if (tail.getInt(i) == EOCD_SIGNATURE
            && (tail.getShort(i + 20) & 0xffff) == tailSize - EOCD_SIZE - i) {
          eocd = i;
          break;
        }
      }
      if (eocd < 0) return null;
      long centralDirectory = tail.getInt(eocd + 16) & 0xffffffffL;
      if (centralDirectory < 32 || centralDirectory > size) return null;
      ByteBuffer footer = read(channel, centralDirectory - 24, 24);
      long blockSize = footer.getLong(0);
      if (footer.getLong(8) != APK_SIG_BLOCK_MAGIC_LO
          || footer.getLong(16) != APK_SIG_BLOCK_MAGIC_HI) {
        return null;
      }
      long start = centralDirectory - blockSize - 8;
      if (blockSize < 24 || blockSize > Integer.MAX_VALUE - 8 || start < 0) return null;
      ByteBuffer block = read(channel, start, (int) (blockSize + 8));
      if (block.getLong(0) != blockSize) return null;
      block.position(8);
      block.limit(block.capacity() - 24);
      return block.slice().order(ByteOrder.LITTLE_ENDIAN);
    }
  }

  /** v2: every signer's first certificate, in signer order. */
  private static Signing v2Signers(ByteBuffer block) {
    try {
      ByteBuffer signers = lengthPrefixed(block);
      List<byte[]> certificates = new ArrayList<>();
      while (signers.hasRemaining()) {
        ByteBuffer signer = lengthPrefixed(signers);
        ByteBuffer signedData = lengthPrefixed(signer);
        lengthPrefixed(signedData); // digests
        List<byte[]> certs = certificates(lengthPrefixed(signedData));
        if (!certs.isEmpty()) certificates.add(certs.get(0));
      }
      return certificates.isEmpty() ? null : new Signing("v2", certificates, new ArrayList<>());
    } catch (BufferUnderflowException | IllegalArgumentException e) {
      return null;
    }
  }

  /**
   * v3 / v3.1: the signer whose SDK range covers {@code sdk}, with its proof-of-rotation lineage.
   * Null when none covers it, as a device of that SDK then falls back to the older scheme.
   */
  private static Signing v3Signer(ByteBuffer block, int sdk, String scheme) {
    try {
      ByteBuffer signers = lengthPrefixed(block);
      while (signers.hasRemaining()) {
        ByteBuffer signer = lengthPrefixed(signers);
        ByteBuffer signedData = lengthPrefixed(signer);
        int minSdk = signer.getInt();
        int maxSdk = signer.getInt();
        if (sdk < minSdk || sdk > maxSdk) continue;
        lengthPrefixed(signedData); // digests
        List<byte[]> certs = certificates(lengthPrefixed(signedData));
        if (certs.isEmpty()) continue;
        signedData.getInt(); // minSdk
        signedData.getInt(); // maxSdk
        List<byte[]> history = new ArrayList<>();
        ByteBuffer attributes = lengthPrefixed(signedData);
        while (attributes.hasRemaining()) {
          ByteBuffer attribute = lengthPrefixed(attributes);
          if (attribute.getInt() == PROOF_OF_ROTATION_ATTR_ID) history = lineage(attribute);
        }
        List<byte[]> current = new ArrayList<>();
        current.add(certs.get(0));
        return new Signing(scheme, current, history);
      }
      return null;
    } catch (BufferUnderflowException | IllegalArgumentException e) {
      return null;
    }
  }

  /** The certificates of a {@code SigningCertificateLineage}, oldest first. */
  private static List<byte[]> lineage(ByteBuffer value) {
    List<byte[]> certificates = new ArrayList<>();
    value.getInt(); // version
    while (value.hasRemaining()) {
      ByteBuffer node = lengthPrefixed(value);
      ByteBuffer signedData = lengthPrefixed(node);
      certificates.add(bytes(lengthPrefixed(signedData)));
    }
    return certificates;
  }

  private static List<byte[]> certificates(ByteBuffer sequence) {
    List<byte[]> certificates = new ArrayList<>();
    while (sequence.hasRemaining()) certificates.add(bytes(lengthPrefixed(sequence)));
    return certificates;
  }

  /**
   * v1: each {@code META-INF/<signer>.RSA|DSA|EC} block's signer certificate, in signer-name order.
   */
  private static Signing v1Signers(Path apk) throws IOException {
    TreeMap<String, byte[]> signers = new TreeMap<>();
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      for (ZipEntry entry : Collections.list(zip.entries())) {
        String name = entry.getName();
        if (!name.startsWith("META-INF/") || name.indexOf('/', "META-INF/".length()) >= 0) continue;
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.endsWith(".RSA") && !upper.endsWith(".DSA") && !upper.endsWith(".EC")) continue;
        try (InputStream in = zip.getInputStream(entry)) {
          byte[] leaf = leafCertificate(in.readAllBytes());
          if (leaf != null) signers.put(name, leaf);
        }
      }
    }
    if (signers.isEmpty()) return null;
    return new Signing("v1", new ArrayList<>(signers.values()), new ArrayList<>());
  }

  /** The signer's own certificate of a PKCS#7 block: the one that issued none of the others. */
  static byte[] leafCertificate(byte[] pkcs7) {
    try {
      Collection<? extends java.security.cert.Certificate> all =
          CertificateFactory.getInstance("X.509")
              .generateCertificates(new ByteArrayInputStream(pkcs7));
      List<X509Certificate> certs = new ArrayList<>();
      for (java.security.cert.Certificate cert : all) {
        if (cert instanceof X509Certificate x509) certs.add(x509);
      }
      for (X509Certificate cert : certs) {
        boolean issuer = false;
        for (X509Certificate other : certs) {
          if (other != cert
              && other.getIssuerX500Principal().equals(cert.getSubjectX500Principal())
              && !other.getSubjectX500Principal().equals(cert.getSubjectX500Principal())) {
            issuer = true;
            break;
          }
        }
        if (!issuer) return cert.getEncoded();
      }
      return certs.isEmpty() ? null : certs.get(0).getEncoded();
    } catch (CertificateException e) {
      return null;
    }
  }

  private static ByteBuffer read(FileChannel channel, long position, int size) throws IOException {
    ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    while (buffer.hasRemaining()) {
      if (channel.read(buffer, position + buffer.position()) < 0) {
        throw new IOException("unexpected end of APK");
      }
    }
    buffer.flip();
    return buffer;
  }

  private static ByteBuffer lengthPrefixed(ByteBuffer buffer) {
    int length = buffer.getInt();
    if (length < 0 || length > buffer.remaining()) {
      throw new IllegalArgumentException("length " + length + " > " + buffer.remaining());
    }
    return slice(buffer, length);
  }

  private static ByteBuffer slice(ByteBuffer buffer, int length) {
    ByteBuffer slice = buffer.slice().order(ByteOrder.LITTLE_ENDIAN);
    slice.limit(length);
    buffer.position(buffer.position() + length);
    return slice;
  }

  private static byte[] bytes(ByteBuffer buffer) {
    byte[] bytes = new byte[buffer.remaining()];
    buffer.get(bytes);
    return bytes;
  }

  /** For log lines: a certificate's SHA-256, as {@code apksigner} prints it. */
  public static String sha256(byte[] certificate) {
    try {
      byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(certificate);
      StringBuilder hex = new StringBuilder();
      for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b));
      return hex.toString();
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private ApkSigners() {}
}
