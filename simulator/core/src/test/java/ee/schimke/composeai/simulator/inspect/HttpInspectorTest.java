package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import ee.schimke.composeai.simulator.net.OkHttpHook;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The inspector against real OkHttp 5, its {@code RealCall} rewritten by {@link OkHttpHook} as the
 * sandbox's class loader rewrites an APK's: a loader of its own serves OkHttp, okio, Kotlin and the
 * inspector, as the sandbox does.
 */
public class HttpInspectorTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  private static HttpServer server;
  private static String base;
  private static CountDownLatch streamRelease;
  private static Class<?> driver;
  private static ServerSocket streamServer;

  @BeforeClass
  public static void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/json",
        ex -> {
          byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.getResponseHeaders().add("Set-Cookie", "session=secret");
          ex.sendResponseHeaders(200, body.length);
          try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
          }
        });
    server.createContext(
        "/refused",
        ex -> {
          byte[] body = "{\"errors\":[\n  \"no kid claim\"]}".getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(401, body.length);
          try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
          }
        });
    server.createContext("/drop", ex -> ex.close());
    server.createContext(
        "/gzip",
        ex -> {
          ByteArrayOutputStream zipped = new ByteArrayOutputStream();
          try (GZIPOutputStream gz = new GZIPOutputStream(zipped)) {
            gz.write("hello gzip".getBytes(StandardCharsets.UTF_8));
          }
          ex.getResponseHeaders().add("Content-Type", "text/plain");
          ex.getResponseHeaders().add("Content-Encoding", "gzip");
          ex.sendResponseHeaders(200, zipped.size());
          try (OutputStream out = ex.getResponseBody()) {
            zipped.writeTo(out);
          }
        });
    server.createContext(
        "/echo",
        ex -> {
          byte[] body = ex.getRequestBody().readAllBytes();
          ex.sendResponseHeaders(201, body.length);
          try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
          }
        });
    server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort();
    streamServer = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
    Thread streaming = new Thread(HttpInspectorTest::serveStreams, "stream-server");
    streaming.setDaemon(true);
    streaming.start();
    driver = Class.forName(InspectorDriver.class.getName(), true, new HookedLoader());
  }

  @AfterClass
  public static void stop() throws IOException {
    server.stop(0);
    streamServer.close();
  }

  /**
   * A chunked body whose first chunk goes out at once and whose rest waits for the test: the JDK's
   * HttpServer holds a flushed chunk back, so this one is written by hand.
   */
  private static void serveStreams() {
    while (!streamServer.isClosed()) {
      try (Socket socket = streamServer.accept()) {
        InputStream in = socket.getInputStream();
        // Up to the end of the request's headers.
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < 4) {
          int b = in.read();
          if (b < 0) break;
          matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        OutputStream out = socket.getOutputStream();
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n"
                    + "Connection: close\r\n\r\n5\r\nfirst\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        streamRelease.await(10, TimeUnit.SECONDS);
        out.write("4\r\nrest\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
      } catch (IOException | InterruptedException e) {
        // Closed by the client or at the end.
      }
    }
  }

  @Before
  public void reset() throws Exception {
    call("record", false);
    call("clear");
    streamRelease = new CountDownLatch(1);
  }

  @Test
  public void aRefusedSimulatedSignInIsLoggedWithTheServersReason() throws Exception {
    String token = RefusedSignInTest.EMULATOR_TOKEN;
    String body = "{\"errors\":[\n  \"no kid claim\"]}";
    for (boolean recording : new boolean[] {false, true}) {
      call("record", recording);
      List<?> refused = (List<?>) call("getAuthorized", base + "/refused?q=1", "Bearer " + token);

      assertEquals("the app still reads the body", body, refused.get(0));
      assertEquals(2, refused.size());
      String line = (String) refused.get(1);
      assertTrue(line, line.startsWith("GET " + base + "/refused answered 401 "));
      assertTrue(line, line.endsWith("It said: {\"errors\":[ \"no kid claim\"]}"));
      assertFalse(line, line.contains(token));
    }
    assertEquals(1, ((List<?>) call("getAuthorized", base + "/refused", "Bearer app")).size());
    assertEquals(1, ((List<?>) call("getAuthorized", base + "/json", "Bearer " + token)).size());
  }

  /** A server may say how long a refusal is, and send it later or never. */
  @Test
  public void aRefusalIsLoggedWithoutWaitingForItsBody() throws Exception {
    try (ServerSocket late = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
      Thread serving =
          new Thread(
              () -> {
                try (Socket socket = late.accept()) {
                  socket.getInputStream().read(new byte[8192]);
                  socket
                      .getOutputStream()
                      .write(
                          "HTTP/1.1 401 Unauthorized\r\nContent-Length: 20\r\n\r\n"
                              .getBytes(StandardCharsets.US_ASCII));
                  streamRelease.await(20, TimeUnit.SECONDS);
                } catch (IOException | InterruptedException e) {
                  // Closed by the client.
                }
              },
              "late-server");
      serving.setDaemon(true);
      serving.start();

      List<?> closed =
          (List<?>)
              call(
                  "closeUnread",
                  "http://127.0.0.1:" + late.getLocalPort() + "/late",
                  "Bearer " + RefusedSignInTest.EMULATOR_TOKEN);
      streamRelease.countDown();

      assertTrue("waited " + closed.get(0) + " ms for the body", (Long) closed.get(0) < 5_000);
      assertEquals(2, closed.size());
      String line = (String) closed.get(1);
      assertTrue(line, line.contains("/late answered 401 "));
      assertFalse(line, line.contains("It said"));
    }
  }

  @Test
  public void notRecordingChangesNothing() throws Exception {
    assertEquals("{\"ok\":true}", call("get", base + "/json"));
    assertEquals(0, list().length());
    assertEquals(1, call("appInterceptorRuns"));
    assertEquals(1, call("clientNetworkInterceptors"));
  }

  @Test
  public void recordsHeadersAndBodiesAndRedactsCredentials() throws Exception {
    call("record", true);
    assertEquals("{\"ok\":true}", call("get", base + "/json"));
    assertEquals("{\"a\":1}", call("post", base + "/echo", "{\"a\":1}"));
    // The app's interceptor still ran, and its client still has only its own.
    assertEquals(2, call("appInterceptorRuns"));
    assertEquals(1, call("clientNetworkInterceptors"));

    JSONArray list = list();
    assertEquals(2, list.length());
    JSONObject get = list.getJSONObject(0);
    assertEquals("complete", get.getString("state"));
    assertEquals(200, get.getInt("code"));
    assertEquals(11, get.getLong("bytes"));

    JSONObject detail = detail(get.getLong("id"), true);
    assertEquals("{\"ok\":true}", detail.getJSONObject("responseBody").getString("text"));
    assertEquals(
        HttpInspector.REDACTED, header(detail.getJSONArray("responseHeaders"), "Set-Cookie"));
    assertEquals(
        "session=secret",
        header(detail(get.getLong("id"), false).getJSONArray("responseHeaders"), "Set-Cookie"));
    // A network interceptor sees what OkHttp's bridge added.
    assertEquals("gzip", header(detail.getJSONArray("requestHeaders"), "Accept-Encoding"));

    JSONObject post = detail(list.getJSONObject(1).getLong("id"), true);
    assertEquals(201, post.getInt("code"));
    assertEquals("{\"a\":1}", post.getJSONObject("requestBody").getString("text"));
    assertTrue(
        post.getJSONObject("requestBody").getString("mimeType").startsWith("application/json"));
  }

  @Test
  public void decodesGzipTheAppNeverSaw() throws Exception {
    call("record", true);
    assertEquals("hello gzip", call("get", base + "/gzip"));
    JSONObject detail = detail(list().getJSONObject(0).getLong("id"), true);
    assertEquals("hello gzip", detail.getJSONObject("responseBody").getString("text"));
  }

  @Test
  public void boundsWhatAGzipBodyInflatesTo() throws IOException {
    ByteArrayOutputStream zipped = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(zipped)) {
      gz.write(new byte[8 * HttpInspector.MAX_BODY]);
    }
    assertTrue(zipped.size() < HttpInspector.MAX_BODY);
    HttpInspector.Decoded decoded = HttpInspector.decode(zipped.toByteArray(), "gzip");
    assertEquals(HttpInspector.MAX_BODY, decoded.bytes().length);
    assertTrue(decoded.truncated());
    HttpInspector.Decoded small = HttpInspector.decode(gzip("hi"), "gzip");
    assertEquals("hi", new String(small.bytes(), StandardCharsets.UTF_8));
    assertFalse(small.truncated());
  }

  private static byte[] gzip(String text) throws IOException {
    ByteArrayOutputStream zipped = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(zipped)) {
      gz.write(text.getBytes(StandardCharsets.UTF_8));
    }
    return zipped.toByteArray();
  }

  @Test
  public void neverReadsAheadOfTheApp() throws Exception {
    call("record", true);
    // Were the inspector to buffer the body, this would wait for the server's 10 s.
    long ms =
        (Long)
            call(
                "readFirst",
                "http://127.0.0.1:" + streamServer.getLocalPort() + "/s",
                5,
                (Runnable) streamRelease::countDown);
    assertTrue(ms + " ms", ms < TimeUnit.SECONDS.toMillis(5));
    JSONObject one = list().getJSONObject(0);
    assertEquals("complete", one.getString("state"));
    assertFalse(one.isNull("code"));
  }

  @Test
  public void writesHar() throws Exception {
    call("record", true);
    call("get", base + "/json?q=a%20b");
    File har = new File(temp.getRoot(), "out/network.har");
    JSONObject result =
        new JSONObject((String) call("command", "{\"har\":\"" + har.getPath() + "\"}"));
    assertEquals(har.getPath(), result.getString("har"));
    JSONObject log = new JSONObject(Files.readString(har.toPath())).getJSONObject("log");
    assertEquals("1.2", log.getString("version"));
    JSONObject entry = log.getJSONArray("entries").getJSONObject(0);
    assertEquals("GET", entry.getJSONObject("request").getString("method"));
    assertEquals(
        "a b",
        entry
            .getJSONObject("request")
            .getJSONArray("queryString")
            .getJSONObject(0)
            .getString("value"));
    assertEquals("HTTP/1.1", entry.getJSONObject("response").getString("httpVersion"));
    assertEquals(
        "{\"ok\":true}",
        entry.getJSONObject("response").getJSONObject("content").getString("text"));
    assertEquals(
        HttpInspector.REDACTED,
        header(entry.getJSONObject("response").getJSONArray("headers"), "Set-Cookie"));
  }

  @Test
  public void writesANetLogTheViewerLoads() throws Exception {
    call("record", true);
    call("get", base + "/json");
    try {
      call("get", base + "/drop");
    } catch (IOException expected) {
      // The server hung up without answering.
    }
    File file = new File(temp.getRoot(), "netlog.json");
    JSONObject result =
        new JSONObject((String) call("command", "{\"netlog\":\"" + file.getPath() + "\"}"));
    assertEquals(file.getPath(), result.getString("netlog"));
    JSONObject log = new JSONObject(Files.readString(file.toPath()));
    NetLogTest.assertViewerLoads(log);
    java.util.List<String> names = NetLogTest.names(log);
    assertTrue(names.toString(), names.contains("BEGIN URL_REQUEST_START_JOB"));
    assertTrue(names.toString(), names.contains("NONE HTTP_TRANSACTION_READ_RESPONSE_HEADERS"));
    assertTrue(names.toString(), names.contains("NONE FAILED"));
    JSONObject start = NetLogTest.first(log, "URL_REQUEST_START_JOB", NetLog.PHASE_BEGIN);
    assertEquals(base + "/json", start.getJSONObject("params").getString("url"));
    JSONArray headers =
        NetLogTest.first(log, "HTTP_TRANSACTION_READ_RESPONSE_HEADERS", NetLog.PHASE_NONE)
            .getJSONObject("params")
            .getJSONArray("headers");
    assertEquals("HTTP/1.1 200 OK", headers.getString(0));
    assertTrue(
        headers.toString(),
        headers.toString().toLowerCase(java.util.Locale.ROOT).contains("set-cookie: <redacted>"));
    JSONObject failed = NetLogTest.first(log, "FAILED", NetLog.PHASE_NONE);
    assertEquals(-324, failed.getJSONObject("params").getInt("net_error"));
  }

  @Test
  public void reportsTheHook() throws Exception {
    JSONObject status = new JSONObject((String) call("command", "{}"));
    assertTrue(status.getString("hook"), status.getString("hook").startsWith("hooked 5."));
  }

  @Test
  public void recordAndReplayHarRoundTripPreservesRedactionAndDecodesGzip() throws Exception {
    // 1. Record real traffic (JSON with Set-Cookie, gzip, and two POSTs with distinct bodies).
    call("record", true);
    assertEquals("{\"ok\":true}", call("get", base + "/json?a=1&ts=100"));
    assertEquals("hello gzip", call("get", base + "/gzip"));
    assertEquals("{\"n\":1}", call("post", base + "/echo", "{\"n\":1}"));
    assertEquals("{\"n\":2}", call("post", base + "/echo", "{\"n\":2}"));
    File har = new File(temp.getRoot(), "recorded.har");
    call("command", "{\"har\":" + JSONObject.quote(har.getPath()) + "}");
    call("record", false);
    call("clear");

    // 2. Load the HAR back with ts ignored; replay answers without hitting network interceptors.
    JSONObject loaded =
        new JSONObject(
            (String)
                call(
                    "command",
                    new JSONObject()
                        .put("replay", har.getPath())
                        .put("ignoreQueryParams", new JSONArray().put("ts"))
                        .toString()));
    assertEquals(4, loaded.getJSONObject("replay").getInt("entries"));
    assertEquals("fail", loaded.getJSONObject("replay").getString("miss"));

    // Different `ts` query param matches; redacted Set-Cookie stays redacted.
    assertEquals(
        "200|" + HttpInspector.REDACTED + "|{\"ok\":true}",
        call("getStatusAndBody", base + "/json?ts=999&a=1"));
    // Gzip response replays cleanly as decoded text.
    assertEquals("hello gzip", call("get", base + "/gzip"));
    // Distinct POST bodies match their own recorded responses.
    assertEquals("{\"n\":2}", call("post", base + "/echo", "{\"n\":2}"));
    assertEquals("{\"n\":1}", call("post", base + "/echo", "{\"n\":1}"));
    // Network interceptors never ran: no socket was opened.
    assertEquals(0, call("appInterceptorRuns"));
    assertEquals(0, call("clientInterceptors"));

    // 3. Unmatched request under default miss=fail throws IOException and notifies miss listener.
    List<String> misses = new ArrayList<>();
    call("setMissListener", (java.util.function.Consumer<String>) misses::add);
    boolean threw = false;
    try {
      call("get", base + "/never-recorded");
    } catch (IOException expected) {
      threw = true;
      assertTrue(expected.getMessage(), expected.getMessage().contains("network replay miss"));
    }
    assertTrue("expected replay miss IOException", threw);
    assertEquals(1, misses.size());

    // 4. Switching replayMiss=pass lets unmatched requests hit the real server.
    call("command", "{\"replayMiss\":\"pass\"}");
    assertEquals("{\"ok\":true}", call("get", base + "/json"));
    assertEquals(1, call("appInterceptorRuns"));
  }

  @Test
  public void perRouteRulesInjectStatusDelayBodyFileAndFaultsAndClearCleanly() throws Exception {
    File profileFile = new File(temp.getRoot(), "profile-missing-fields.json");
    Files.writeString(profileFile.toPath(), "{\"partial\":true}");

    JSONObject cfg =
        new JSONObject()
            .put(
                "routes",
                new JSONArray()
                    .put(
                        new JSONObject()
                            .put(
                                "match",
                                new JSONObject().put("method", "GET").put("url", base + "/json*"))
                            .put("respond", new JSONObject().put("status", 503).put("delayMs", 50)))
                    .put(
                        new JSONObject()
                            .put("match", new JSONObject().put("url", "*/v1/profile"))
                            .put(
                                "respond",
                                new JSONObject()
                                    .put("status", 200)
                                    .put("bodyFile", profileFile.getPath())))
                    .put(
                        new JSONObject()
                            .put("match", new JSONObject().put("host", "*.analytics.example"))
                            .put("fail", "connectionReset")));

    JSONObject status = new JSONObject((String) call("command", cfg.toString()));
    assertEquals(3, status.getInt("routes"));

    // 1. 503 with delayMs on /json
    long t0 = System.nanoTime();
    assertEquals("503||", call("getStatusAndBody", base + "/json"));
    long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
    assertTrue("expected >= 40ms delay, got " + elapsedMs, elapsedMs >= 40);

    // 2. bodyFile served for a completely offline host (no DNS/socket!)
    assertEquals(
        "200||{\"partial\":true}",
        call("getStatusAndBody", "https://offline.invalid/v1/profile"));

    // 3. connectionReset throws SocketException
    boolean resetThrew = false;
    try {
      call("get", "https://events.analytics.example/collect");
    } catch (java.net.SocketException expected) {
      resetThrew = true;
    }
    assertTrue("expected SocketException", resetThrew);

    // 4. Clearing routes lets /json recover against the real server
    JSONObject cleared = new JSONObject((String) call("command", "{\"clearRoutes\":true}"));
    assertEquals(0, cleared.getInt("routes"));
    assertEquals("{\"ok\":true}", call("get", base + "/json"));
  }

  private static JSONArray list() throws Exception {
    return new JSONObject((String) call("command", "{\"limit\":100}")).getJSONArray("exchanges");
  }

  private static JSONObject detail(long id, boolean redact) throws Exception {
    return new JSONObject(
        (String) call("command", "{\"exchange\":" + id + ",\"redact\":" + redact + "}"));
  }

  private static String header(JSONArray headers, String name) throws Exception {
    for (int i = 0; i < headers.length(); i++) {
      JSONObject h = headers.getJSONObject(i);
      if (h.getString("name").equalsIgnoreCase(name)) return h.getString("value");
    }
    return null;
  }

  private static Object call(String method, Object... args) throws Exception {
    for (Method m : driver.getMethods()) {
      if (!m.getName().equals(method) || m.getParameterCount() != args.length) continue;
      try {
        return m.invoke(null, args);
      } catch (InvocationTargetException e) {
        throw (Exception) e.getCause();
      }
    }
    throw new NoSuchMethodException(method);
  }

  /** Serves OkHttp, okio, Kotlin, org.json and the simulator's classes itself, RealCall hooked. */
  private static final class HookedLoader extends URLClassLoader {
    private static final String[] OWN = {
      "okhttp3.", "okio.", "kotlin.", "org.json.", "ee.schimke.composeai.simulator."
    };

    HookedLoader() throws MalformedURLException {
      super(classPath(), ClassLoader.getPlatformClassLoader());
    }

    private static URL[] classPath() throws MalformedURLException {
      List<URL> urls = new ArrayList<>();
      for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
        urls.add(new File(entry).toURI().toURL());
      }
      return urls.toArray(new URL[0]);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded != null) return loaded;
        boolean own = false;
        for (String prefix : OWN) own |= name.startsWith(prefix);
        // The hook itself runs outside the sandbox: the test's own copy.
        if (!own || name.startsWith("ee.schimke.composeai.simulator.net.OkHttpHook")) {
          return HttpInspectorTest.class.getClassLoader().loadClass(name);
        }
        String path = name.replace('.', '/') + ".class";
        try (InputStream in = getResourceAsStream(path)) {
          if (in == null) throw new ClassNotFoundException(name);
          byte[] bytes = in.readAllBytes();
          if (OkHttpHook.wants(path)) {
            try (InputStream version =
                getResourceAsStream(OkHttpHook.OKHTTP_VERSION_CLASS + ".class")) {
              bytes = OkHttpHook.rewrite(bytes, version.readAllBytes());
            }
          }
          Class<?> c = defineClass(name, bytes, 0, bytes.length);
          if (resolve) resolveClass(c);
          return c;
        } catch (IOException e) {
          throw new ClassNotFoundException(name, e);
        }
      }
    }
  }
}
