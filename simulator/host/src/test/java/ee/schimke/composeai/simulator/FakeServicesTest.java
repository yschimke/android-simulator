package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Map;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.junit.Test;

public class FakeServicesTest {

  @Test
  public void unityAnswersItsAnalyticsAndRemoteSettings() {
    Map<String, FakeServices.Answer> answers = FakeServices.answers(" Unity ");
    assertEquals(
        java.util.List.of("cdp.cloud.unity3d.com", "config.uca.cloud.unity3d.com"),
        java.util.List.copyOf(answers.keySet()));
    assertEquals(200, answers.get("cdp.cloud.unity3d.com").status());
    assertEquals("{}", answers.get("config.uca.cloud.unity3d.com").body());
    assertThrows(IllegalArgumentException.class, () -> FakeServices.answers("unity,nope"));
  }

  @Test
  public void eachRequestOnAConnectionIsAnsweredItsBodyRead() throws Exception {
    FakeServices.Answer answer =
        FakeServices.answers("unity").get("config.uca.cloud.unity3d.com");
    String requests =
        "POST / HTTP/1.1\r\nHost: config.uca.cloud.unity3d.com\r\nContent-Type: application/json\r\n"
            + "Content-Length: 11\r\n\r\n{\"a\":\"bcd\"}"
            + "POST /v1/events HTTP/1.1\r\nHost: config.uca.cloud.unity3d.com\r\n"
            + "Transfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2;x=y\r\nde\r\n0\r\nTrailer: t\r\n\r\n"
            + "GET /?q=1 HTTP/1.1\r\nHost: config.uca.cloud.unity3d.com\r\nConnection: close\r\n\r\n"
            + "GET /never HTTP/1.1\r\n\r\n";
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    FakeServices.serve(
        new ByteArrayInputStream(requests.getBytes(StandardCharsets.ISO_8859_1)),
        out,
        "https",
        answer,
        null);
    String responses = out.toString(StandardCharsets.ISO_8859_1);
    String one =
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n"
            + "Connection: keep-alive\r\n\r\n{}";
    String last =
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n"
            + "Connection: close\r\n\r\n{}";
    // Three answers, the bodies read past (plain and chunked), and none after the close.
    assertEquals(one + one + last, responses);
  }

  @Test
  public void aPlainHttpAnswerEndsItsConnection() throws Exception {
    FakeServices.Answer answer = FakeServices.answers("unity").get("cdp.cloud.unity3d.com");
    FakeServices.Head first =
        FakeServices.Head.read(
            new ByteArrayInputStream(
                "POST http://cdp.cloud.unity3d.com/v1/events HTTP/1.1\r\nContent-Length: 0\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1)));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    // The next request on the connection names another host: it must not get this answer.
    FakeServices.serve(
        new ByteArrayInputStream(
            "GET http://example.com/account HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)),
        out,
        "http",
        answer,
        first);
    assertEquals(
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n"
            + "Connection: close\r\n\r\n{}",
        out.toString(StandardCharsets.ISO_8859_1));
  }

  @Test
  public void aHeadIsItsRequestLineAndHeadersAlone() throws Exception {
    InputStream in =
        new ByteArrayInputStream(
            "CONNECT cdp.cloud.unity3d.com:443 HTTP/1.1\r\nHost: x\r\n\r\n\u0016\u0003\u0001"
                .getBytes(StandardCharsets.ISO_8859_1));
    FakeServices.Head head = FakeServices.Head.read(in);
    assertEquals("CONNECT", head.method);
    assertEquals("cdp.cloud.unity3d.com:443", head.target);
    assertEquals("x", head.header("HOST"));
    // The TLS handshake after it is left for the TLS socket.
    assertEquals(3, in.available());
    assertNull(FakeServices.Head.read(new ByteArrayInputStream(new byte[0])));
    assertEquals("cdp.cloud.unity3d.com", FakeServices.hostOf("CDP.cloud.unity3d.com:443"));
    assertEquals("::1", FakeServices.hostOf("[::1]:8080"));
  }

  @Test
  public void aHeadTheRelayStartedReadingIsReadToItsEnd() throws Exception {
    // ProxyRelay has read the request line; the rest of the head follows on the socket.
    FakeServices.Head head =
        FakeServices.Head.read(
            new ByteArrayInputStream("Host: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)),
            "CONNECT cdp.cloud.unity3d.com:443 HTTP/1.1\r\n".getBytes(StandardCharsets.ISO_8859_1));
    assertEquals("CONNECT", head.method);
    assertEquals("cdp.cloud.unity3d.com:443", head.target);
    assertEquals("x", head.header("host"));
    // Nothing prepared: the relay passes every host on.
    assertEquals(false, FakeServices.answersHost("cdp.cloud.unity3d.com"));
  }

  @Test
  public void aPlainRequestGoesToTheHostInOriginForm() throws Exception {
    FakeServices.Head head =
        FakeServices.Head.read(
            new ByteArrayInputStream(
                "GET http://example.com/a/b?c=d HTTP/1.1\r\nHost: example.com\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1)));
    assertEquals(
        "GET /a/b?c=d HTTP/1.1\r\nHost: example.com\r\n\r\n",
        new String(head.originForm(), StandardCharsets.ISO_8859_1));
  }

  @Test
  public void anAuthenticatedUpstreamGetsItsCredentialsUnlessTheClientSentSome() throws Exception {
    FakeServices.Upstream upstream = new FakeServices.Upstream("proxy", 8080, "Basic abc=");
    FakeServices.Head connect =
        FakeServices.Head.read(
            new ByteArrayInputStream(
                "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1)));
    assertEquals(
        "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n"
            + "Proxy-Authorization: Basic abc=\r\n\r\n",
        new String(connect.toProxy(upstream), StandardCharsets.ISO_8859_1));
    FakeServices.Head own =
        FakeServices.Head.read(
            new ByteArrayInputStream(
                "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic x\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1)));
    assertEquals(
        "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic x\r\n\r\n",
        new String(own.toProxy(upstream), StandardCharsets.ISO_8859_1));
    assertEquals(
        new String(connect.raw, StandardCharsets.ISO_8859_1),
        new String(connect.toProxy(new FakeServices.Upstream("proxy", 8080)), StandardCharsets.ISO_8859_1));
  }

  @Test
  public void aForwardedPlainRequestClosesItsConnectionSoTheNextIsDispatchedAfresh()
      throws Exception {
    FakeServices.Head head =
        FakeServices.Head.read(
            new ByteArrayInputStream(
                ("GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\n"
                        + "Proxy-Connection: keep-alive\r\nconnection: Keep-Alive\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1)));
    assertEquals(
        "GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n",
        new String(head.closing(head.originForm()), StandardCharsets.ISO_8859_1));
    assertEquals(
        "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\n"
            + "Proxy-Authorization: Basic abc=\r\nConnection: close\r\n\r\n",
        new String(
            head.closing(head.toProxy(new FakeServices.Upstream("proxy", 8080, "Basic abc="))),
            StandardCharsets.ISO_8859_1));
  }

  @Test
  public void eachSchemeKeepsItsOwnUpstream() {
    String[] keys = {"http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort"};
    String[] saved = new String[keys.length];
    for (int i = 0; i < keys.length; i++) saved[i] = System.getProperty(keys[i]);
    try {
      System.setProperty("http.proxyHost", "plain-proxy");
      System.setProperty("http.proxyPort", "3128");
      System.setProperty("https.proxyHost", "tls-proxy");
      System.setProperty("https.proxyPort", "8443");
      assertEquals(new FakeServices.Upstream("plain-proxy", 3128), FakeServices.Upstream.current("http"));
      assertEquals(new FakeServices.Upstream("tls-proxy", 8443), FakeServices.Upstream.current("https"));
    } finally {
      for (int i = 0; i < keys.length; i++) {
        if (saved[i] == null) System.clearProperty(keys[i]);
        else System.setProperty(keys[i], saved[i]);
      }
    }
  }

  @Test
  public void aResponseEndedByItsConnectionReachesTheClientAtOnce() throws Exception {
    java.net.InetAddress loopback = java.net.InetAddress.getLoopbackAddress();
    try (java.net.ServerSocket origin = new java.net.ServerSocket(0, 1, loopback);
        java.net.ServerSocket proxy = new java.net.ServerSocket(0, 1, loopback)) {
      Thread server =
          new Thread(
              () -> {
                try (java.net.Socket s = origin.accept()) {
                  s.getOutputStream()
                      .write("HTTP/1.0 200 OK\r\n\r\nhello".getBytes(StandardCharsets.ISO_8859_1));
                } catch (java.io.IOException ignored) {
                  // The test fails on what the client reads.
                }
              });
      server.start();
      try (java.net.Socket client = new java.net.Socket(loopback, proxy.getLocalPort())) {
        java.net.Socket accepted = proxy.accept();
        client.setSoTimeout(20_000);
        java.net.Socket far = new java.net.Socket(loopback, origin.getLocalPort());
        Thread relay =
            new Thread(
                () -> {
                  // As handle() does: the client's socket closes once the pipe is done.
                  try (accepted) {
                    FakeServices.pipe(accepted, accepted.getInputStream(), far);
                  } catch (java.io.IOException ignored) {
                    // The test fails on what the client reads.
                  }
                });
        relay.start();
        long start = System.nanoTime();
        // The client keeps its own half open, as one waiting for the end of the response does.
        String response = new String(client.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(response, response.endsWith("hello"));
        assertTrue("took " + ms + " ms", ms < 2_000);
        client.close();
        relay.join(10_000);
      }
      server.join(10_000);
    }
  }

  @Test
  public void theUpstreamIsAnHttpProxyUrlOrHostAndPort() {
    assertEquals(
        new FakeServices.Upstream("127.0.0.1", 39115),
        FakeServices.Upstream.parse("http://127.0.0.1:39115"));
    assertEquals(
        new FakeServices.Upstream("proxy", 8080), FakeServices.Upstream.parse(" proxy:8080/ "));
    assertEquals(new FakeServices.Upstream("proxy", 80), FakeServices.Upstream.parse("http://proxy"));
    FakeServices.Upstream authenticated =
        FakeServices.Upstream.parse("http://us%40er:p%3Ass@proxy:8080");
    assertEquals("proxy", authenticated.host());
    // Base64 of "us@er:p:ss", the user info decoded.
    assertEquals("Basic dXNAZXI6cDpzcw==", authenticated.authorization());
    // A '+' in user info is a plus, as libcurl reads it, not a form-encoded space.
    assertEquals(
        "Basic " + java.util.Base64.getEncoder().encodeToString("user+tag:p+ass".getBytes()),
        FakeServices.Upstream.parse("http://user+tag:p+ass@proxy:8080").authorization());
    assertNull(FakeServices.Upstream.parse("socks5://proxy:1080"));
    assertNull(FakeServices.Upstream.parse(""));
    assertNull(FakeServices.Upstream.parse(null));
  }

  @Test
  public void theMintedCertificateIsTrustedForTheHostsThroughTheCa() throws Exception {
    Path dir = Files.createTempDirectory("fake-services-test");
    Path caPem =
        FakeServices.mint(dir, FakeServices.answers("unity").keySet());

    KeyStore leafStore = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(dir.resolve("leaf.p12"))) {
      leafStore.load(in, "android-simulator".toCharArray());
    }
    Certificate[] chain = leafStore.getCertificateChain("leaf");
    assertEquals(2, chain.length);
    X509Certificate leaf = (X509Certificate) chain[0];
    assertTrue(
        leaf.getSubjectAlternativeNames().stream()
            .map(n -> n.get(1))
            .toList()
            .containsAll(
                java.util.List.of("cdp.cloud.unity3d.com", "config.uca.cloud.unity3d.com")));

    KeyStore trust = KeyStore.getInstance("PKCS12");
    trust.load(null, null);
    try (InputStream in = Files.newInputStream(caPem)) {
      trust.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
    }
    TrustManagerFactory factory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(trust);
    X509TrustManager manager =
        (X509TrustManager)
            Arrays.stream(factory.getTrustManagers())
                .filter(m -> m instanceof X509TrustManager)
                .findFirst()
                .orElseThrow();
    // Throws unless the chain leads to the CA.
    manager.checkServerTrusted(
        Arrays.copyOf(chain, chain.length, X509Certificate[].class), "RSA");
  }
}
