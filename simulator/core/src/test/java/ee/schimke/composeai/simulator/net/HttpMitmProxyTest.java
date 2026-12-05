package ee.schimke.composeai.simulator.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public final class HttpMitmProxyTest {

  @After
  public void tearDown() {
    HttpMitmProxy.rules().clear();
    HttpMitmProxy.clearExchanges();
    HttpMitmProxy.stop();
  }

  @Test
  public void certificateAuthorityMintsValidLeafAndTrustsIt() throws Exception {
    MitmCertificateAuthority ca = new MitmCertificateAuthority();
    X509Certificate cert = ca.caCertificate();
    assertNotNull(cert);
    assertTrue(cert.getBasicConstraints() >= 0);
    assertNotNull(ca.serverSslContext("api.example.com"));
    assertNotNull(ca.serverSslContext("127.0.0.1"));
  }

  @Test
  public void rewriteRulesMatchWildcardHostAndMergeJson() throws Exception {
    HttpRewriteRules rules = new HttpRewriteRules();
    HttpRewriteRules.Rule rule =
        rules.add(
            new JSONObject()
                .put("id", "flags")
                .put("host", "*.example.com")
                .put("path", "/v1/flags*")
                .put("method", "GET")
                .put(
                    "rewrite",
                    new JSONObject()
                        .put(
                            "jsonMerge",
                            new JSONObject()
                                .put("features", new JSONObject().put("earlyUi", true))
                                .put("removed", JSONObject.NULL))));

    assertNotNull(rules.match("GET", "api.example.com", "/v1/flags?sdk=36"));
    assertEquals(rule.id, rules.match("GET", "example.com", "/v1/flags").id);
    assertFalse(rule.matches("POST", "api.example.com", "/v1/flags"));

    byte[] merged =
        rule.rewrite.applyToBody(
            "{\"features\":{\"earlyUi\":false,\"keep\":42},\"removed\":\"bye\"}"
                .getBytes(StandardCharsets.UTF_8));
    JSONObject out = new JSONObject(new String(merged, StandardCharsets.UTF_8));
    assertTrue(out.getJSONObject("features").getBoolean("earlyUi"));
    assertEquals(42, out.getJSONObject("features").getInt("keep"));
    assertFalse(out.has("removed"));
  }

  @Test
  public void mitmProxyMocksPlainHttpAndRewritesUpstreamJson() throws Exception {
    HttpMitmProxy proxy = HttpMitmProxy.start();
    Proxy javaProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", HttpMitmProxy.port()));

    // 1. Mock rule: short-circuits without hitting any real server.
    HttpMitmProxy.rules()
        .add(
            new JSONObject()
                .put("id", "mock-flags")
                .put("host", "mock.invalid")
                .put("path", "/flags")
                .put(
                    "mock",
                    new JSONObject()
                        .put("status", 200)
                        .put("json", new JSONObject().put("enabled", true))));

    HttpURLConnection mockConn =
        (HttpURLConnection) new URL("http://mock.invalid/flags").openConnection(javaProxy);
    assertEquals(200, mockConn.getResponseCode());
    String mockBody = readAll(mockConn);
    assertTrue(new JSONObject(mockBody).getBoolean("enabled"));

    // 2. Rewrite rule over a real local upstream server.
    try (ServerSocket upstream =
        new ServerSocket(0, 8, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}))) {
      int upstreamPort = upstream.getLocalPort();
      Thread serverThread =
          new Thread(
              () -> {
                try (Socket s = upstream.accept()) {
                  BufferedReader r =
                      new BufferedReader(
                          new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                  String line;
                  while ((line = r.readLine()) != null && !line.isEmpty()) {}
                  byte[] body =
                      "{\"flags\":{\"beta\":false,\"unchanged\":7}}"
                          .getBytes(StandardCharsets.UTF_8);
                  OutputStream out = s.getOutputStream();
                  out.write(
                      ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                              + body.length
                              + "\r\nConnection: close\r\n\r\n")
                          .getBytes(StandardCharsets.ISO_8859_1));
                  out.write(body);
                  out.flush();
                } catch (IOException ignored) {
                }
              });
      serverThread.start();

      HttpMitmProxy.rules()
          .add(
              new JSONObject()
                  .put("id", "rewrite-local")
                  .put("host", "127.0.0.1")
                  .put("path", "/config")
                  .put(
                      "rewrite",
                      new JSONObject()
                          .put(
                              "jsonMerge",
                              new JSONObject()
                                  .put("flags", new JSONObject().put("beta", true)))));

      HttpURLConnection rwConn =
          (HttpURLConnection)
              new URL("http://127.0.0.1:" + upstreamPort + "/config").openConnection(javaProxy);
      assertEquals(200, rwConn.getResponseCode());
      JSONObject rewritten = new JSONObject(readAll(rwConn));
      assertTrue(rewritten.getJSONObject("flags").getBoolean("beta"));
      assertEquals(7, rewritten.getJSONObject("flags").getInt("unchanged"));
      serverThread.join(2000);
    }

    assertEquals(2, HttpMitmProxy.exchanges().size());
    assertNotNull(proxy);
  }

  @Test
  public void mitmProxyTerminatesHttpsConnectAndMocksResponse() throws Exception {
    HttpMitmProxy.start();
    Proxy javaProxy =
        new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", HttpMitmProxy.port()));

    HttpMitmProxy.rules()
        .add(
            new JSONObject()
                .put("id", "https-mock")
                .put("host", "flags.example.test")
                .put("path", "/v1/experiments")
                .put(
                    "mock",
                    new JSONObject()
                        .put("status", 200)
                        .put("json", new JSONObject().put("newComposer", true))));

    HttpsURLConnection conn =
        (HttpsURLConnection)
            new URL("https://flags.example.test/v1/experiments").openConnection(javaProxy);
    conn.setSSLSocketFactory(HttpMitmProxy.certificateAuthority().clientSslContext().getSocketFactory());
    assertEquals(200, conn.getResponseCode());
    JSONObject resp = new JSONObject(readAll(conn));
    assertTrue(resp.getBoolean("newComposer"));
  }

  private static String readAll(HttpURLConnection conn) throws IOException {
    try (var in = conn.getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
