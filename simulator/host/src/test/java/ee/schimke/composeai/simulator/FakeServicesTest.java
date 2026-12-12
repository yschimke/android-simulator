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
  public void theUpstreamIsAnHttpProxyUrlOrHostAndPort() {
    assertEquals(
        new FakeServices.Upstream("127.0.0.1", 39115),
        FakeServices.Upstream.parse("http://127.0.0.1:39115"));
    assertEquals(
        new FakeServices.Upstream("proxy", 8080), FakeServices.Upstream.parse(" proxy:8080/ "));
    assertEquals(new FakeServices.Upstream("proxy", 80), FakeServices.Upstream.parse("http://proxy"));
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
