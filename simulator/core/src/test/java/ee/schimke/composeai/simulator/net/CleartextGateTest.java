package ee.schimke.composeai.simulator.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Config;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Domain;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownServiceException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

public class CleartextGateTest {

  @BeforeClass
  public static void install() {
    assertTrue(NetworkGate.install().contains("sockets"));
  }

  @After
  public void reset() {
    CleartextGate.install(null);
    CleartextGate.enforce(true);
    CleartextGate.appCode(null);
    CleartextGate.clearPermitted();
  }

  private static Config config(boolean cleartext, Domain... domains) {
    return new Config(
        List.of(domains),
        cleartext,
        List.of(NetworkSecurityConfig.Anchor.named("system")),
        Collections.emptyList(),
        null);
  }

  /** targetSdk 34, no cleartext but to the emulator's host alias and *.dev.example. */
  private static NetworkSecurityConfig devConfig() {
    return new NetworkSecurityConfig(
        "@xml/network_security_config",
        34,
        config(false),
        List.of(
            config(true, new Domain("10.0.2.2", false), new Domain("dev.example", true)),
            config(false, new Domain("api.dev.example", false))),
        Collections.emptyList());
  }

  @Test
  public void androidDefaultsFollowTargetSdkAndUsesCleartextTraffic() {
    assertTrue(NetworkSecurityConfig.defaults(27, null).isCleartextTrafficPermitted("x.com"));
    assertFalse(NetworkSecurityConfig.defaults(28, null).isCleartextTrafficPermitted("x.com"));
    assertTrue(NetworkSecurityConfig.defaults(34, true).isCleartextTrafficPermitted("x.com"));
    assertFalse(NetworkSecurityConfig.defaults(26, false).isCleartextTrafficPermitted("x.com"));
    assertEquals(
        List.of("system", "user"), NetworkSecurityConfig.defaults(23, null).base.trustAnchors);
    assertEquals(List.of("system"), NetworkSecurityConfig.defaults(24, null).base.trustAnchors);
  }

  @Test
  public void anExactDomainWinsThenTheLongestSubdomainMatch() {
    NetworkSecurityConfig c = devConfig();
    assertTrue(c.isCleartextTrafficPermitted("10.0.2.2"));
    assertFalse(c.isCleartextTrafficPermitted("10.0.2.20"));
    assertTrue(c.isCleartextTrafficPermitted("dev.example"));
    assertTrue(c.isCleartextTrafficPermitted("Staging.Dev.Example."));
    assertFalse(c.isCleartextTrafficPermitted("api.dev.example"));
    // Not a subdomain: only a name ending in ".dev.example".
    assertFalse(c.isCleartextTrafficPermitted("notdev.example"));
    assertFalse(c.isCleartextTrafficPermitted("example.com"));
    // Some configuration forbids it, so the host-less question says no.
    assertFalse(c.isCleartextTrafficPermitted());
    assertEquals("domain-config *.dev.example", c.decide("a.dev.example").get("config"));
    assertEquals("base-config", c.decide("example.com").get("config"));
  }

  @Test
  public void findsTheHostOfACleartextRequest() {
    // A direct request is for the host the client connected by, whatever Host header it sent.
    assertEquals("api.example", host("GET /a HTTP/1.1\r\nHost: allowed.example\r\n\r\n", "Api.Example"));
    assertEquals("socket.host", host("POST /a HTTP/1.0\r\n\r\n", "socket.host"));
    assertEquals("proxied.com", host("GET http://user@proxied.com:81/p HTTP/1.1\r\n\r\n", "proxy"));
    assertEquals("::1", host("GET http://[::1]:8080/ HTTP/1.1\r\n\r\n", "proxy"));
    assertEquals("h2c.com", host("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", "h2c.com"));
    // Too short to tell yet.
    assertEquals(CleartextGate.UNDECIDED, host("GE", "x"));
    assertEquals(CleartextGate.UNDECIDED, host("GET ", "x"));
    assertEquals(CleartextGate.UNDECIDED, host("GET htt", "proxy"));
    assertEquals(CleartextGate.UNDECIDED, host("GET http://proxied.co", "proxy"));
    assertEquals(CleartextGate.UNDECIDED, host("GET /", "x"));
    assertEquals(CleartextGate.UNDECIDED, host("GET /a HTTP/1.", "x"));
    assertEquals("x", host("GET /a HTTP/1.1\n", "x"));
    // Another protocol's command that starts like a request: Redis's inline GET.
    assertNull(host("GET /session\r\n", "redis.example"));
    assertNull(host("PUT /k value\r\n", "x"));
    // A tunnel for TLS, a TLS handshake and other protocols are not cleartext HTTP.
    assertNull(host("CONNECT api.com:443 HTTP/1.1\r\nHost: api.com:443\r\n\r\n", "proxy"));
    assertNull(CleartextGate.cleartextHttpHost(new byte[] {0x16, 3, 1, 0, 5}, 0, 5, "x"));
    assertNull(host("SSH-2.0-OpenSSH_9.6\r\n", "x"));
    assertNull(host("hello world HTTP/1.1\r\n", "x"));
    assertNull(host("GET ftp://x HTTP/1.1\r\n", "x"));
  }

  private static String host(String request, String socketHost) {
    byte[] b = request.getBytes(StandardCharsets.ISO_8859_1);
    return CleartextGate.cleartextHttpHost(b, 0, b.length, socketHost);
  }

  @Test
  public void aCleartextRequestTheConfigForbidsNeverLeaves() throws Exception {
    CleartextGate.install(devConfig());
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      int port = server.getLocalPort();
      // Permitted: the request reaches the server.
      try (Socket socket = connect("10.0.2.2", port)) {
        send(socket, "GET / HTTP/1.1\r\nHost: 10.0.2.2:" + port + "\r\n\r\n");
        try (Socket accepted = server.accept()) {
          byte[] got = accepted.getInputStream().readNBytes(5);
          assertEquals("GET /", new String(got, StandardCharsets.ISO_8859_1));
        }
      }
      // Forbidden: refused as HttpURLConnection on a device refuses it, whatever the Host header.
      long before = CleartextGate.refusedCount();
      try (Socket socket = connect(port)) {
        send(socket, "GET / HTTP/1.1\r\nHost: 10.0.2.2\r\n\r\n");
        fail("cleartext to 127.0.0.1 was sent");
      } catch (IOException e) {
        assertFalse(e instanceof UnknownServiceException);
        assertEquals("Cleartext HTTP traffic to 127.0.0.1 not permitted", e.getMessage());
      }
      try (Socket accepted = server.accept()) {
        assertEquals(-1, accepted.getInputStream().read());
      }
      assertEquals(before + 1, CleartextGate.refusedCount());
      // A request line split across writes is refused once it can be told apart.
      try (Socket socket = connect(port)) {
        OutputStream out = socket.getOutputStream();
        out.write("GE".getBytes(StandardCharsets.ISO_8859_1));
        out.write("T /long-path HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        fail("a split cleartext request was sent");
      } catch (IOException e) {
        assertEquals("Cleartext HTTP traffic to 127.0.0.1 not permitted", e.getMessage());
      }
      try (Socket accepted = server.accept()) {
        byte[] got = accepted.getInputStream().readAllBytes();
        assertTrue(new String(got, StandardCharsets.ISO_8859_1), got.length <= 2);
      }
      // TLS to the same host goes.
      try (Socket socket = connect(port)) {
        socket.getOutputStream().write(new byte[] {0x16, 3, 1, 0, 1});
        try (Socket accepted = server.accept()) {
          assertEquals(0x16, accepted.getInputStream().read());
        }
      }
      // Turned off, or a caller that is not the app's: sent.
      CleartextGate.enforce(false);
      try (Socket socket = connect(port)) {
        send(socket, "GET / HTTP/1.1\r\n\r\n");
        server.accept().close();
      }
      CleartextGate.enforce(true);
      CleartextGate.appCode(type -> false);
      try (Socket socket = connect(port)) {
        send(socket, "GET / HTTP/1.1\r\n\r\n");
        server.accept().close();
      }
    }
  }

  /** localhost permitted, everything else not: the clients' own requests, end to end. */
  private static NetworkSecurityConfig localhostOnly() {
    return new NetworkSecurityConfig(
        "test",
        34,
        config(false),
        List.of(config(true, new Domain("localhost", false))),
        Collections.emptyList());
  }

  @Test
  public void okHttpFailsAsOnADevice() throws Exception {
    CleartextGate.install(localhostOnly());
    try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      okhttp3.OkHttpClient client = new okhttp3.OkHttpClient();
      // 127.0.0.1 is not "localhost": the config names hosts, not addresses.
      okhttp3.Request request =
          new okhttp3.Request.Builder().url("http://127.0.0.1:" + server.getLocalPort()).build();
      try (okhttp3.Response response = client.newCall(request).execute()) {
        fail("cleartext to 127.0.0.1 was sent: " + response);
      } catch (UnknownServiceException e) {
        assertEquals(
            "CLEARTEXT communication to 127.0.0.1 not permitted by network security policy",
            e.getMessage());
      }
      client.dispatcher().executorService().shutdown();
      client.connectionPool().evictAll();
    }
  }

  @Test
  public void httpUrlConnectionFailsAsOnADevice() throws Exception {
    CleartextGate.install(localhostOnly());
    try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      java.net.HttpURLConnection connection =
          (java.net.HttpURLConnection)
              new java.net.URL("http://127.0.0.1:" + server.getLocalPort() + "/")
                  .openConnection();
      try {
        connection.getResponseCode();
        fail("cleartext to 127.0.0.1 was sent");
      } catch (IOException e) {
        assertEquals("Cleartext HTTP traffic to 127.0.0.1 not permitted", e.getMessage());
      } finally {
        connection.disconnect();
      }
      // With no proxy selection it is only refused on the wire, which it reports in its own words.
      java.net.HttpURLConnection direct =
          (java.net.HttpURLConnection)
              new java.net.URL("http://127.0.0.1:" + server.getLocalPort() + "/")
                  .openConnection(java.net.Proxy.NO_PROXY);
      try {
        direct.getResponseCode();
        fail("cleartext to 127.0.0.1 was sent");
      } catch (IOException e) {
        // Refused all the same.
      } finally {
        direct.disconnect();
      }
    }
  }

  /** A server's one answer, on a thread of its own. */
  private static Thread answerOnce(ServerSocket server) {
    Thread thread =
        new Thread(
            () -> {
              try (Socket socket = server.accept()) {
                socket.getInputStream().read(new byte[4096]);
                socket
                    .getOutputStream()
                    .write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                            .getBytes(StandardCharsets.ISO_8859_1));
              } catch (IOException ignored) {
                // The client's assertion says what went wrong.
              }
            });
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  @Test
  public void aPermittedAddressIsLetThroughAtItsPortOnly() throws Exception {
    CleartextGate.install(localhostOnly());
    try (ServerSocket emulator = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        ServerSocket other = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      CleartextGate.permit("127.0.0.1", emulator.getLocalPort());

      answerOnce(emulator);
      java.net.HttpURLConnection connection =
          (java.net.HttpURLConnection)
              new java.net.URL("http://127.0.0.1:" + emulator.getLocalPort() + "/")
                  .openConnection();
      assertEquals(200, connection.getResponseCode());
      connection.disconnect();

      answerOnce(emulator);
      okhttp3.OkHttpClient client = new okhttp3.OkHttpClient();
      try (okhttp3.Response response =
          client
              .newCall(
                  new okhttp3.Request.Builder()
                      .url("http://127.0.0.1:" + emulator.getLocalPort())
                      .build())
              .execute()) {
        assertEquals(200, response.code());
      }

      for (String kind : List.of("okhttp", "httpurlconnection")) {
        String url = "http://127.0.0.1:" + other.getLocalPort() + "/";
        try {
          if (kind.equals("okhttp")) {
            client.newCall(new okhttp3.Request.Builder().url(url).build()).execute().close();
          } else {
            ((java.net.HttpURLConnection) new java.net.URL(url).openConnection())
                .getResponseCode();
          }
          fail(kind + " reached another port of a permitted host");
        } catch (IOException e) {
          assertTrue(e.getMessage(), e.getMessage().contains("127.0.0.1 not permitted"));
        }
      }
      client.dispatcher().executorService().shutdown();
      client.connectionPool().evictAll();
    }
    assertTrue(CleartextGate.isCleartextTrafficPermitted("127.0.0.1"));
    assertFalse(CleartextGate.isCleartextTrafficPermitted("127.0.0.10"));
    assertFalse(CleartextGate.isCleartextTrafficPermitted("example.com"));
  }

  @Test
  public void withoutAConfigEverythingIsPermitted() throws Exception {
    assertTrue(CleartextGate.isCleartextTrafficPermitted("example.com"));
    assertTrue(CleartextGate.isCleartextTrafficPermitted());
    assertNull(CleartextGate.refusal("example.com", 80));
  }

  private static Socket connect(int port) throws IOException {
    Socket socket = new Socket();
    // By address: getLoopbackAddress() would carry the name "localhost".
    socket.connect(
        new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port), 2000);
    return socket;
  }

  /** Connected by [name] (the emulator's 10.0.2.2 reaches the loopback). */
  private static Socket connect(String name, int port) throws IOException {
    Socket socket = new Socket();
    socket.connect(new InetSocketAddress(name, port), 2000);
    return socket;
  }

  private static void send(Socket socket, String request) throws IOException {
    OutputStream out = socket.getOutputStream();
    out.write(request.getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
  }
}
