package ee.schimke.composeai.simulator.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Pure-Java X.509 v3 certificate authority for {@link HttpMitmProxy}.
 *
 * <p>Generates an ephemeral RSA-2048 CA key pair and self-signed CA certificate in memory (zero
 * external dependencies, zero JDK-internal APIs), mints per-host leaf certificates with {@code
 * SubjectAlternativeName} entries on demand, and builds a composite {@link X509TrustManager} that
 * trusts both the platform roots and this CA.
 */
public final class MitmCertificateAuthority {

  private static final DateTimeFormatter UTC_TIME =
      DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC);

  // OIDs
  private static final int[] OID_SHA256_WITH_RSA = {1, 2, 840, 113549, 1, 1, 11};
  private static final int[] OID_COMMON_NAME = {2, 5, 4, 3};
  private static final int[] OID_BASIC_CONSTRAINTS = {2, 5, 29, 19};
  private static final int[] OID_KEY_USAGE = {2, 5, 29, 15};
  private static final int[] OID_EXT_KEY_USAGE = {2, 5, 29, 37};
  private static final int[] OID_SERVER_AUTH = {1, 3, 6, 1, 5, 5, 7, 3, 1};
  private static final int[] OID_SUBJECT_ALT_NAME = {2, 5, 29, 17};

  private static final SecureRandom RANDOM = new SecureRandom();

  private final KeyPair caKeyPair;
  private final X509Certificate caCert;
  private final X509TrustManager trustManager;
  private final SSLContext clientSslContext;
  private final Map<String, SSLContext> hostContexts = new ConcurrentHashMap<>();

  private SSLContext previousDefaultSslContext;
  private SSLSocketFactory previousHttpsSocketFactory;
  private boolean defaultTrustInstalled;

  public MitmCertificateAuthority() {
    try {
      KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
      gen.initialize(2048, RANDOM);
      this.caKeyPair = gen.generateKeyPair();
      this.caCert =
          signCertificate(
              "android-simulator MITM CA",
              "android-simulator MITM CA",
              caKeyPair.getPublic().getEncoded(),
              caKeyPair.getPrivate(),
              true,
              null);
      this.trustManager = buildCompositeTrustManager(caCert);
      this.clientSslContext = SSLContext.getInstance("TLS");
      this.clientSslContext.init(null, new TrustManager[] {trustManager}, RANDOM);
    } catch (Exception e) {
      throw new IllegalStateException("Failed to initialize MITM CA", e);
    }
  }

  public X509Certificate caCertificate() {
    return caCert;
  }

  public X509TrustManager trustManager() {
    return trustManager;
  }

  /** Client-side {@link SSLContext} that trusts both the platform roots and this CA. */
  public SSLContext clientSslContext() {
    return clientSslContext;
  }

  /**
   * Installs this CA's composite {@link SSLContext} as the JVM default and {@link
   * HttpsURLConnection} default socket factory.
   */
  public synchronized void installDefaultTrust() {
    if (defaultTrustInstalled) return;
    try {
      previousDefaultSslContext = SSLContext.getDefault();
      previousHttpsSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
      SSLContext.setDefault(clientSslContext);
      HttpsURLConnection.setDefaultSSLSocketFactory(clientSslContext.getSocketFactory());
      defaultTrustInstalled = true;
    } catch (Exception e) {
      throw new IllegalStateException("Failed to install MITM trust store", e);
    }
  }

  /** Restores the previous default {@link SSLContext} and {@link HttpsURLConnection} factory. */
  public synchronized void restoreDefaultTrust() {
    if (!defaultTrustInstalled) return;
    if (previousDefaultSslContext != null) {
      SSLContext.setDefault(previousDefaultSslContext);
    }
    if (previousHttpsSocketFactory != null) {
      HttpsURLConnection.setDefaultSSLSocketFactory(previousHttpsSocketFactory);
    }
    defaultTrustInstalled = false;
  }

  /** Returns a cached server-side {@link SSLContext} with a leaf certificate for {@code host}. */
  public SSLContext serverSslContext(String host) {
    String normalized = host == null || host.isBlank() ? "localhost" : host.trim().toLowerCase();
    return hostContexts.computeIfAbsent(normalized, this::createServerSslContext);
  }

  private SSLContext createServerSslContext(String host) {
    try {
      X509Certificate leaf =
          signCertificate(
              host,
              "android-simulator MITM CA",
              caKeyPair.getPublic().getEncoded(),
              caKeyPair.getPrivate(),
              false,
              host);
      KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
      ks.load(null, null);
      char[] pass = "sim".toCharArray();
      ks.setKeyEntry("leaf", caKeyPair.getPrivate(), pass, new Certificate[] {leaf, caCert});
      KeyManagerFactory kmf =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(ks, pass);
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(kmf.getKeyManagers(), null, RANDOM);
      return ctx;
    } catch (Exception e) {
      throw new IllegalStateException("Failed to mint MITM certificate for " + host, e);
    }
  }

  private static X509TrustManager buildCompositeTrustManager(X509Certificate ca) throws Exception {
    TrustManagerFactory defaultTmf =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    defaultTmf.init((KeyStore) null);
    X509TrustManager defaultTm = findX509TrustManager(defaultTmf);

    KeyStore customKs = KeyStore.getInstance(KeyStore.getDefaultType());
    customKs.load(null, null);
    customKs.setCertificateEntry("sim-mitm-ca", ca);
    TrustManagerFactory customTmf =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    customTmf.init(customKs);
    X509TrustManager customTm = findX509TrustManager(customTmf);

    return new X509TrustManager() {
      @Override
      public void checkClientTrusted(X509Certificate[] chain, String authType)
          throws java.security.cert.CertificateException {
        try {
          customTm.checkClientTrusted(chain, authType);
        } catch (java.security.cert.CertificateException e) {
          defaultTm.checkClientTrusted(chain, authType);
        }
      }

      @Override
      public void checkServerTrusted(X509Certificate[] chain, String authType)
          throws java.security.cert.CertificateException {
        try {
          customTm.checkServerTrusted(chain, authType);
        } catch (java.security.cert.CertificateException e) {
          defaultTm.checkServerTrusted(chain, authType);
        }
      }

      @Override
      public X509Certificate[] getAcceptedIssuers() {
        X509Certificate[] base = defaultTm.getAcceptedIssuers();
        X509Certificate[] combined = new X509Certificate[base.length + 1];
        System.arraycopy(base, 0, combined, 0, base.length);
        combined[base.length] = ca;
        return combined;
      }
    };
  }

  private static X509TrustManager findX509TrustManager(TrustManagerFactory tmf) {
    for (TrustManager tm : tmf.getTrustManagers()) {
      if (tm instanceof X509TrustManager x) return x;
    }
    throw new IllegalStateException("No X509TrustManager found");
  }

  private static X509Certificate signCertificate(
      String subjectCn,
      String issuerCn,
      byte[] subjectPublicKeyInfoDer,
      PrivateKey issuerKey,
      boolean isCa,
      String sanHost)
      throws Exception {
    Instant now = Instant.now();
    Instant notBefore = now.minus(1, ChronoUnit.DAYS);
    Instant notAfter = now.plus(365, ChronoUnit.DAYS);

    byte[] version = derExplicit(0, derInteger(BigInteger.valueOf(2))); // v3
    byte[] serial = derInteger(new BigInteger(63, RANDOM).abs().add(BigInteger.ONE));
    byte[] sigAlg = derSequence(derOid(OID_SHA256_WITH_RSA), derNull());
    byte[] issuer = derName(issuerCn);
    byte[] validity = derSequence(derUtcTime(notBefore), derUtcTime(notAfter));
    byte[] subject = derName(subjectCn);

    ByteArrayOutputStream exts = new ByteArrayOutputStream();
    if (isCa) {
      // BasicConstraints: cA=TRUE
      exts.write(derExtension(OID_BASIC_CONSTRAINTS, true, derSequence(derBoolean(true))));
      // KeyUsage: keyCertSign (bit 5) | cRLSign (bit 6) => 0x06, unused bits 1
      exts.write(derExtension(OID_KEY_USAGE, true, derBitString(new byte[] {0x06}, 1)));
    } else {
      exts.write(derExtension(OID_BASIC_CONSTRAINTS, true, derSequence()));
      // KeyUsage: digitalSignature (bit 0) | keyEncipherment (bit 2) => 0xA0, unused bits 5
      exts.write(derExtension(OID_KEY_USAGE, true, derBitString(new byte[] {(byte) 0xA0}, 5)));
      exts.write(derExtension(OID_EXT_KEY_USAGE, false, derSequence(derOid(OID_SERVER_AUTH))));
      if (sanHost != null && !sanHost.isBlank()) {
        exts.write(derExtension(OID_SUBJECT_ALT_NAME, false, derSan(sanHost)));
      }
    }
    byte[] extensions = derExplicit(3, derSequence(exts.toByteArray()));

    byte[] tbsCert =
        derSequence(
            version,
            serial,
            sigAlg,
            issuer,
            validity,
            subject,
            subjectPublicKeyInfoDer,
            extensions);

    Signature signer = Signature.getInstance("SHA256withRSA");
    signer.initSign(issuerKey, RANDOM);
    signer.update(tbsCert);
    byte[] sigBytes = signer.sign();

    byte[] certDer = derSequence(tbsCert, sigAlg, derBitString(sigBytes, 0));
    CertificateFactory cf = CertificateFactory.getInstance("X.509");
    return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));
  }

  private static byte[] derName(String cn) {
    byte[] attr = derSequence(derOid(OID_COMMON_NAME), derUtf8String(cn));
    return derSequence(derSet(attr));
  }

  private static byte[] derExtension(int[] oid, boolean critical, byte[] value) {
    if (critical) {
      return derSequence(derOid(oid), derBoolean(true), derOctetString(value));
    }
    return derSequence(derOid(oid), derOctetString(value));
  }

  private static byte[] derSan(String host) {
    if (NetworkGate.isLiteral(host)) {
      try {
        byte[] ip = InetAddress.getByName(host).getAddress();
        return derSequence(derTaggedPrimitive(7, ip)); // iPAddress [7]
      } catch (Exception ignored) {
        // Fall through to dNSName.
      }
    }
    return derSequence(derTaggedPrimitive(2, host.getBytes(StandardCharsets.US_ASCII)));
  }

  private static byte[] derSequence(byte[]... items) {
    return derTag(0x30, concat(items));
  }

  private static byte[] derSet(byte[]... items) {
    return derTag(0x31, concat(items));
  }

  private static byte[] derExplicit(int tagNo, byte[] content) {
    return derTag(0xA0 | tagNo, content);
  }

  private static byte[] derTaggedPrimitive(int tagNo, byte[] content) {
    return derTag(0x80 | tagNo, content);
  }

  private static byte[] derInteger(BigInteger value) {
    return derTag(0x02, value.toByteArray());
  }

  private static byte[] derBoolean(boolean value) {
    return derTag(0x01, new byte[] {(byte) (value ? 0xFF : 0x00)});
  }

  private static byte[] derNull() {
    return new byte[] {0x05, 0x00};
  }

  private static byte[] derOctetString(byte[] bytes) {
    return derTag(0x04, bytes);
  }

  private static byte[] derUtf8String(String s) {
    return derTag(0x0C, s.getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] derUtcTime(Instant instant) {
    return derTag(0x17, UTC_TIME.format(instant).getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] derBitString(byte[] bytes, int unusedBits) {
    byte[] out = new byte[bytes.length + 1];
    out[0] = (byte) unusedBits;
    System.arraycopy(bytes, 0, out, 1, bytes.length);
    return derTag(0x03, out);
  }

  private static byte[] derOid(int[] oid) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(oid[0] * 40 + oid[1]);
    for (int i = 2; i < oid.length; i++) {
      int v = oid[i];
      if (v < 0x80) {
        out.write(v);
      } else {
        byte[] buf = new byte[5];
        int len = 0;
        buf[len++] = (byte) (v & 0x7F);
        v >>>= 7;
        while (v > 0) {
          buf[len++] = (byte) ((v & 0x7F) | 0x80);
          v >>>= 7;
        }
        for (int j = len - 1; j >= 0; j--) out.write(buf[j]);
      }
    }
    return derTag(0x06, out.toByteArray());
  }

  private static byte[] derTag(int tag, byte[] content) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
    out.write(tag);
    int len = content.length;
    if (len < 0x80) {
      out.write(len);
    } else if (len <= 0xFF) {
      out.write(0x81);
      out.write(len);
    } else if (len <= 0xFFFF) {
      out.write(0x82);
      out.write((len >>> 8) & 0xFF);
      out.write(len & 0xFF);
    } else {
      out.write(0x83);
      out.write((len >>> 16) & 0xFF);
      out.write((len >>> 8) & 0xFF);
      out.write(len & 0xFF);
    }
    out.writeBytes(content);
    return out.toByteArray();
  }

  private static byte[] concat(byte[]... arrays) {
    int total = 0;
    for (byte[] a : arrays) total += a.length;
    byte[] out = new byte[total];
    int pos = 0;
    for (byte[] a : arrays) {
      System.arraycopy(a, 0, out, pos, a.length);
      pos += a.length;
    }
    return out;
  }
}
