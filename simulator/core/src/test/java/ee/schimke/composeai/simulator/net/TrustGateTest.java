package ee.schimke.composeai.simulator.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Anchor;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Config;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Domain;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Pin;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Real TLS handshakes against a server whose certificate a private test CA issued
 * ({@code network-security/}), through the platform's default trust manager once {@link
 * TrustGate} is installed.
 */
public class TrustGateTest {

  private static X509Certificate ca;
  private static X509Certificate otherCa;
  private static ServerSocket server;
  private static Thread acceptor;

  @BeforeClass
  public static void serve() throws Exception {
    TrustGate.install();
    ca = certificate("ca.pem");
    otherCa = certificate("other-ca.pem");
    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (InputStream in = resource("server.p12")) {
      keys.load(in, "changeit".toCharArray());
    }
    KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509", "SunJSSE");
    kmf.init(keys, "changeit".toCharArray());
    SSLContext context = SSLContext.getInstance("TLS", "SunJSSE");
    context.init(kmf.getKeyManagers(), null, null);
    javax.net.ssl.SSLSocketFactory tls = context.getSocketFactory();
    // A plain listener whose connections are wrapped in TLS: an SSLServerSocket cannot accept once
    // NetworkGate's socket factory is installed, which another test in this JVM may have done.
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    acceptor =
        new Thread(
            () -> {
              while (!server.isClosed()) {
                try {
                  Socket plain = server.accept();
                  SSLSocket socket = (SSLSocket) tls.createSocket(plain, null, true);
                  socket.setUseClientMode(false);
                  Thread one = new Thread(() -> answer(socket), "tls-test-connection");
                  one.setDaemon(true);
                  one.start();
                } catch (IOException e) {
                  // Closed.
                }
              }
            },
            "tls-test-server");
    acceptor.setDaemon(true);
    acceptor.start();
  }

  /** Answers one connection's request with an empty 204; a refused handshake just ends it. */
  private static void answer(SSLSocket connection) {
    try (SSLSocket socket = connection) {
      socket.setSoTimeout(10_000);
      socket.startHandshake();
      socket.getInputStream().read(new byte[4096]);
      OutputStream out = socket.getOutputStream();
      out.write(
          "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
              .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
      out.flush();
    } catch (IOException e) {
      // A refused handshake, or a client that asked nothing.
    }
  }

  @AfterClass
  public static void stop() throws IOException {
    server.close();
  }

  @After
  public void reset() {
    CleartextGate.install(null);
    CleartextGate.enforce(true);
    CleartextGate.appCode(null);
    TrustGate.userCertificates(Collections.emptyList());
  }

  private static InputStream resource(String name) {
    InputStream in = TrustGateTest.class.getResourceAsStream("/network-security/" + name);
    if (in == null) throw new IllegalStateException("missing test resource " + name);
    return in;
  }

  private static X509Certificate certificate(String name) throws Exception {
    try (InputStream in = resource(name)) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
  }

  private static Anchor raw(String name, X509Certificate cert, boolean overridePins) {
    return new Anchor(name, overridePins, List.of(cert));
  }

  private static Config config(List<Anchor> anchors, List<Pin> pins, String expiration, Domain... d) {
    return new Config(List.of(d), false, anchors, pins, expiration);
  }

  private static void install(Config base, Config... domains) {
    CleartextGate.install(
        new NetworkSecurityConfig("test", 34, base, List.of(domains), Collections.emptyList()));
  }

  /** A handshake with [host] through the platform's default trust manager: null, or its failure. */
  private static String handshake(String host) throws Exception {
    X509TrustManager platform = TrustGate.platformDefault();
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, new TrustManager[] {platform}, null);
    try (SSLSocket socket =
        (SSLSocket) context.getSocketFactory().createSocket(host, server.getLocalPort())) {
      socket.setSoTimeout(10_000);
      SSLParameters params = socket.getSSLParameters();
      params.setEndpointIdentificationAlgorithm("HTTPS");
      socket.setSSLParameters(params);
      socket.startHandshake();
      return null;
    } catch (SSLHandshakeException e) {
      return withoutAlert(e);
    }
  }

  /**
   * An OkHttp client that gives up rather than hanging the suite, and that resolves every name to
   * the loopback address the server listens on: the system resolver may answer {@code localhost}
   * with {@code ::1} too, which nothing serves.
   */
  private static okhttp3.OkHttpClient client() {
    return new okhttp3.OkHttpClient.Builder()
        .dns(host -> List.of(InetAddress.getLoopbackAddress()))
        .callTimeout(java.time.Duration.ofSeconds(20))
        .readTimeout(java.time.Duration.ofSeconds(10))
        .build();
  }

  /** The failure's message without the alert JSSE names first ("(certificate_unknown) "). */
  private static String withoutAlert(SSLHandshakeException e) {
    return e.getMessage().replaceFirst("^\\([a-z_]+\\) ", "");
  }

  private static final String UNTRUSTED =
      "java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.";

  @Test
  public void aResourceAnchorTrustsItsCa() throws Exception {
    install(config(List.of(raw("@raw/test_ca", ca, false)), List.of(), null));
    assertNull(handshake("localhost"));
    install(config(List.of(raw("@raw/other_ca", otherCa, false)), List.of(), null));
    assertEquals(UNTRUSTED, handshake("localhost"));
  }

  @Test
  public void theSystemsRootsDoNotTrustAPrivateCa() throws Exception {
    install(config(List.of(Anchor.named("system")), List.of(), null));
    assertEquals(UNTRUSTED, handshake("localhost"));
  }

  @Test
  public void aDomainConfigsAnchorsApplyToItsDomainOnly() throws Exception {
    Config dev =
        config(
            List.of(raw("@raw/test_ca", ca, false)),
            List.of(),
            null,
            new Domain("localhost", false));
    install(config(List.of(Anchor.named("system")), List.of(), null), dev);
    assertNull(handshake("localhost"));
    // 127.0.0.1 is the same server, but the base config: the system's roots.
    assertEquals(UNTRUSTED, handshake("127.0.0.1"));
  }

  @Test
  public void userCertificatesAreTrustedOnlyThroughAUserAnchor() throws Exception {
    install(config(List.of(Anchor.named("system"), Anchor.named("user")), List.of(), null));
    assertEquals(UNTRUSTED, handshake("localhost"));
    TrustGate.userCertificates(List.of(ca));
    assertNull(handshake("localhost"));
    install(config(List.of(Anchor.named("system")), List.of(), null));
    assertEquals(UNTRUSTED, handshake("localhost"));
  }

  @Test
  public void debugOverridesAddTheirAnchorsEverywhere() throws Exception {
    CleartextGate.install(
        new NetworkSecurityConfig(
            "test",
            34,
            config(List.of(Anchor.named("system")), List.of(), null),
            List.of(),
            List.of(raw("@raw/test_ca", ca, false))));
    assertNull(handshake("localhost"));
  }

  @Test
  public void pinsMustMatchUnlessTheAnchorOverridesThemOrTheyExpired() throws Exception {
    Pin right = new Pin("SHA-256", TrustGate.spkiSha256(ca));
    Pin wrong = new Pin("SHA-256", TrustGate.spkiSha256(otherCa));
    assertNotEquals(right.value, wrong.value);
    List<Anchor> anchors = List.of(raw("@raw/test_ca", ca, false));
    install(config(anchors, List.of(right), "2999-01-01"));
    assertNull(handshake("localhost"));
    install(config(anchors, List.of(wrong), "2999-01-01"));
    assertEquals("Pin verification failed", handshake("localhost"));
    install(config(anchors, List.of(wrong), "2000-01-01"));
    assertNull(handshake("localhost"));
    install(config(List.of(raw("@raw/test_ca", ca, true)), List.of(wrong), null));
    assertNull(handshake("localhost"));
  }

  @Test
  public void aDebugOverrideThatOverridesPinsWinsOverTheSameCaInTheConfig() throws Exception {
    Pin wrong = new Pin("SHA-256", TrustGate.spkiSha256(otherCa));
    CleartextGate.install(
        new NetworkSecurityConfig(
            "test",
            34,
            config(List.of(raw("@raw/test_ca", ca, false)), List.of(wrong), null),
            List.of(),
            List.of(raw("@raw/debug_ca", ca, true))));
    assertNull(handshake("localhost"));
  }

  @Test
  public void aPinMatchesOnlyTheValidatedPathNotTheAnchorsOtherCas() throws Exception {
    // A resource holding both CAs: only the one that issued the server's chain is on its path.
    Anchor both = new Anchor("@raw/both", false, List.of(otherCa, ca));
    install(
        config(
            List.of(both), List.of(new Pin("SHA-256", TrustGate.spkiSha256(otherCa))), null));
    assertEquals("Pin verification failed", handshake("localhost"));
    install(
        config(List.of(both), List.of(new Pin("SHA-256", TrustGate.spkiSha256(ca))), null));
    assertNull(handshake("localhost"));
    // The same for the user's CAs.
    TrustGate.userCertificates(List.of(otherCa, ca));
    install(
        config(
            List.of(Anchor.named("user")),
            List.of(new Pin("SHA-256", TrustGate.spkiSha256(otherCa))),
            null));
    assertEquals("Pin verification failed", handshake("localhost"));
  }

  @Test
  public void theSimulatorsOwnHandshakesUseTheJvmsRoots() throws Exception {
    install(config(List.of(raw("@raw/test_ca", ca, false)), List.of(), null));
    CleartextGate.appCode(type -> false);
    String failure = handshake("localhost");
    // The JVM's own refusal, not the config's: the test CA is not among its roots.
    assertTrue(failure, failure != null && !failure.equals(UNTRUSTED));
    // Turned off, the app's handshakes are the JVM's too.
    CleartextGate.appCode(null);
    CleartextGate.enforce(false);
    String off = handshake("localhost");
    assertTrue(off, off != null && !off.equals(UNTRUSTED));
  }

  @Test
  public void anAppsOwnKeyStoreBypassesTheConfig() throws Exception {
    install(config(List.of(Anchor.named("system")), List.of(), null));
    KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
    store.load(null, null);
    store.setCertificateEntry("ca", ca);
    javax.net.ssl.TrustManagerFactory factory =
        javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
    factory.init(store);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, factory.getTrustManagers(), null);
    try (SSLSocket socket =
        (SSLSocket) context.getSocketFactory().createSocket("localhost", server.getLocalPort())) {
      socket.setSoTimeout(10_000);
      socket.startHandshake();
    }
  }

  @Test
  public void okHttpTrustsTheConfigsCa() throws Exception {
    install(config(List.of(raw("@raw/test_ca", ca, false)), List.of(), null));
    okhttp3.OkHttpClient client = client();
    try (okhttp3.Response response =
        client
            .newCall(
                new okhttp3.Request.Builder()
                    .url("https://localhost:" + server.getLocalPort() + "/")
                    .build())
            .execute()) {
      assertEquals(204, response.code());
    }
    install(config(List.of(Anchor.named("system")), List.of(), null));
    okhttp3.OkHttpClient fresh = client();
    try (okhttp3.Response response =
        fresh
            .newCall(
                new okhttp3.Request.Builder()
                    .url("https://localhost:" + server.getLocalPort() + "/")
                    .build())
            .execute()) {
      fail("an untrusted server answered " + response.code());
    } catch (SSLHandshakeException e) {
      assertEquals(UNTRUSTED, withoutAlert(e));
    }
    List<okhttp3.OkHttpClient> clients = new ArrayList<>(List.of(client, fresh));
    for (okhttp3.OkHttpClient c : clients) {
      c.dispatcher().executorService().shutdown();
      c.connectionPool().evictAll();
    }
  }

  @Test
  public void theHostAwareCheckAnswersTheValidatedPathWithItsAnchor() throws Exception {
    install(config(List.of(raw("@raw/test_ca", ca, false)), List.of(), null));
    X509Certificate leaf;
    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (InputStream in = resource("server.p12")) {
      keys.load(in, "changeit".toCharArray());
    }
    leaf = (X509Certificate) keys.getCertificate(keys.aliases().nextElement());
    // The server sent only its leaf: the answer still ends in the CA that anchors it.
    Object answer =
        TrustGate.platformDefault()
            .getClass()
            .getMethod("checkServerTrusted", X509Certificate[].class, String.class, String.class)
            .invoke(TrustGate.platformDefault(), new X509Certificate[] {leaf}, "RSA", "localhost");
    assertEquals(List.of(leaf, ca), answer);
  }

  @Test
  public void aCrossSignedPathIsFollowedToTheTrustedRoot() throws Exception {
    X509Certificate leaf = certificate("cross/leaf.pem");
    X509Certificate intA = certificate("cross/intA.pem");
    X509Certificate intB = certificate("cross/intB.pem");
    X509Certificate rootA = certificate("cross/rootA.pem");
    X509Certificate rootB = certificate("cross/rootB.pem");
    X509Certificate[] chain = {leaf, intB, intA};
    // intB comes first and issues the leaf too, but only rootA is trusted: backtrack to intA.
    assertEquals(List.of(leaf, intA, rootA), TrustGate.trustedPath(chain, List.of(rootA)));
    assertEquals(List.of(leaf, intB, rootB), TrustGate.trustedPath(chain, List.of(rootB)));
    // So a pin on the trusted root holds, and one on the other root fails.
    NetworkSecurityConfig pinned =
        new NetworkSecurityConfig(
            "test",
            34,
            config(
                List.of(raw("@raw/root_a", rootA, false)),
                List.of(new Pin("SHA-256", TrustGate.spkiSha256(rootA))),
                null),
            List.of(),
            List.of());
    assertEquals(
        List.of(leaf, intA, rootA), TrustGate.check(pinned, null, chain, "RSA", null, null));
    NetworkSecurityConfig wrong =
        new NetworkSecurityConfig(
            "test",
            34,
            config(
                List.of(raw("@raw/root_a", rootA, false)),
                List.of(new Pin("SHA-256", TrustGate.spkiSha256(rootB))),
                null),
            List.of(),
            List.of());
    try {
      TrustGate.check(wrong, null, chain, "RSA", null, null);
      fail("a pin on the untrusted root held");
    } catch (java.security.cert.CertificateException e) {
      assertEquals("Pin verification failed", e.getMessage());
    }
  }

  @Test
  public void anExpiredCrossSignedIntermediateIsNotThePinnedPath() throws Exception {
    X509Certificate leaf = certificate("cross/leaf.pem");
    X509Certificate intA = certificate("cross/intA.pem");
    X509Certificate expiredIntB = certificate("cross/intBExpired.pem");
    X509Certificate rootA = certificate("cross/rootA.pem");
    X509Certificate rootB = certificate("cross/rootB.pem");
    // Both roots trusted, but the path through B uses an expired intermediate: PKIX goes via A.
    X509Certificate[] chain = {leaf, expiredIntB, intA};
    assertEquals(List.of(leaf, intA, rootA), TrustGate.trustedPath(chain, List.of(rootB, rootA)));
    Anchor both = new Anchor("@raw/roots", false, List.of(rootB, rootA));
    NetworkSecurityConfig pinnedA =
        new NetworkSecurityConfig(
            "test",
            34,
            config(List.of(both), List.of(new Pin("SHA-256", TrustGate.spkiSha256(rootA))), null),
            List.of(),
            List.of());
    assertEquals(
        List.of(leaf, intA, rootA), TrustGate.check(pinnedA, null, chain, "RSA", null, null));
    NetworkSecurityConfig pinnedB =
        new NetworkSecurityConfig(
            "test",
            34,
            config(List.of(both), List.of(new Pin("SHA-256", TrustGate.spkiSha256(rootB))), null),
            List.of(),
            List.of());
    try {
      TrustGate.check(pinnedB, null, chain, "RSA", null, null);
      fail("a pin on the root of the expired path held");
    } catch (java.security.cert.CertificateException e) {
      assertEquals("Pin verification failed", e.getMessage());
    }
  }

  @Test
  public void pinsExpireAtTheStartOfTheirExpirationDate() {
    java.time.LocalDate today = java.time.LocalDate.now();
    assertTrue(TrustGate.expired(today.toString()));
    assertTrue(TrustGate.expired(today.minusDays(1).toString()));
    assertFalse(TrustGate.expired(today.plusDays(1).toString()));
    assertFalse(TrustGate.expired(null));
  }

  @Test
  public void anUnpaddedPinMatchesItsDigest() throws Exception {
    String padded = TrustGate.spkiSha256(ca);
    assertTrue(padded, padded.endsWith("="));
    String unpadded = padded.replaceAll("=+$", "");
    install(
        config(
            List.of(raw("@raw/test_ca", ca, false)),
            List.of(new Pin("SHA-256", unpadded)),
            null));
    assertNull(handshake("localhost"));
  }

  @Test
  public void theHostnameUnawareCheckRefusesWhenDomainsHaveTheirOwnConfig() throws Exception {
    X509Certificate leaf = serverLeaf();
    Config base = config(List.of(raw("@raw/test_ca", ca, false)), List.of(), null);
    // Base config only: the two-argument check can use it.
    install(base);
    TrustGate.platformDefault().checkServerTrusted(new X509Certificate[] {leaf}, "RSA");
    // A domain-config exists: without the host it cannot be chosen, so Android refuses.
    install(
        base,
        config(
            List.of(raw("@raw/test_ca", ca, false)),
            List.of(new Pin("SHA-256", TrustGate.spkiSha256(otherCa))),
            null,
            new Domain("localhost", false)));
    try {
      TrustGate.platformDefault().checkServerTrusted(new X509Certificate[] {leaf}, "RSA");
      fail("the base config was used for a check without a host");
    } catch (java.security.cert.CertificateException e) {
      assertTrue(e.getMessage(), e.getMessage().startsWith("Domain specific configurations"));
    }
  }

  private static X509Certificate serverLeaf() throws Exception {
    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (InputStream in = resource("server.p12")) {
      keys.load(in, "changeit".toCharArray());
    }
    return (X509Certificate) keys.getCertificate(keys.aliases().nextElement());
  }

  @Test
  public void okHttpsCertificatePinnerFindsTheConfigsCa() throws Exception {
    install(config(List.of(raw("@raw/test_ca", ca, false)), List.of(), null));
    assertTrue(List.of(TrustGate.platformDefault().getAcceptedIssuers()).contains(ca));
    // OkHttp's JVM chain cleaner builds its roots from getAcceptedIssuers(): with the config's CA
    // among them, a pin on that CA holds.
    okhttp3.OkHttpClient client =
        client()
            .newBuilder()
            .certificatePinner(
                new okhttp3.CertificatePinner.Builder()
                    .add("localhost", "sha256/" + TrustGate.spkiSha256(ca))
                    .build())
            .build();
    try (okhttp3.Response response =
        client
            .newCall(
                new okhttp3.Request.Builder()
                    .url("https://localhost:" + server.getLocalPort() + "/")
                    .build())
            .execute()) {
      assertEquals(204, response.code());
    } finally {
      client.dispatcher().executorService().shutdown();
      client.connectionPool().evictAll();
    }
  }

  @Test
  public void httpsUrlConnectionTrustsTheConfigsCa() throws Exception {
    install(config(List.of(raw("@raw/test_ca", ca, false)), List.of(), null));
    javax.net.ssl.HttpsURLConnection connection =
        (javax.net.ssl.HttpsURLConnection)
            new java.net.URL("https://localhost:" + server.getLocalPort() + "/")
                .openConnection(java.net.Proxy.NO_PROXY);
    connection.setConnectTimeout(10_000);
    connection.setReadTimeout(10_000);
    try {
      assertEquals(204, connection.getResponseCode());
    } finally {
      connection.disconnect();
    }
  }
}
