package ee.schimke.composeai.simulator;

import ee.schimke.composeai.chromium.Chromium;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * The WebView's engine against a real headless Chromium and pages served from this JVM: loads and
 * their callbacks, the page's own navigations paused for {@code shouldOverrideUrlLoading}, an app's
 * scheme stopped, the Java bridge both ways, assets, dialogs, console and cookies. Skipped where no
 * Chromium is installed.
 */
public class WebViewTabTest {

  private static final String PAGE =
      "<!doctype html><html><head><title>Home</title><meta name=viewport"
          + " content='width=device-width'></head><body style='margin:0'><a id=next href='/next'"
          + " style='display:block;width:300px;height:80px'>Next page</a><button id=app"
          + " style='display:block;width:300px;height:80px'"
          + " onclick=\"location.href='myapp://cb?x=1'\">Open app</button>"
          + "<script>console.log('hello', 42)</script></body></html>";

  private static HttpServer server;
  private static Chromium chromium;
  private static String base;
  private WebViewTab tab;
  private Recorder recorder;

  @BeforeClass
  public static void start() throws Exception {
    assumeTrue("no Chromium installed", Chromium.find() != null);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> respond(exchange, 200, PAGE));
    server.createContext(
        "/next", exchange -> respond(exchange, 200, "<!doctype html><title>Next</title><p>Two"));
    server.createContext(
        "/headers",
        exchange ->
            respond(
                exchange,
                200,
                "<!doctype html><title>"
                    + exchange.getRequestHeaders().getFirst("X-Test")
                    + "</title>"));
    server.createContext(
        "/redirect",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "myapp://cb?x=2");
          respond(exchange, 302, "");
        });
    server.createContext("/missing", exchange -> respond(exchange, 404, "<p>gone"));
    server.createContext(
        "/hop",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "/next");
          respond(exchange, 302, "");
        });
    server.createContext(
        "/set-cookie",
        exchange -> {
          exchange.getResponseHeaders().add("Set-Cookie", "fromServer=1; Path=/");
          respond(exchange, 200, "<!doctype html><title>set</title>");
        });
    server.createContext(
        "/echo-cookie",
        exchange ->
            respond(
                exchange,
                200,
                "<!doctype html><title>cookie:"
                    + exchange.getRequestHeaders().getFirst("Cookie")
                    + "</title>"));
    server.start();
    base = "http://10.0.2.2:" + server.getAddress().getPort();
    chromium = Chromium.shared();
  }

  @AfterClass
  public static void stop() {
    if (server != null) server.stop(0);
  }

  @Before
  public void openTab() {
    recorder = new Recorder();
    tab = WebViewTab.open(chromium, recorder, 360, 640, 2.0, "TestAgent/1.0 wv");
  }

  @After
  public void closeTab() {
    if (tab != null) tab.close();
  }

  private static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body)
      throws java.io.IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
    exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  /** Answers requests as a WebView does with a client that overrides only what [override] says. */
  private final class Recorder implements WebViewTab.Client {
    final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    final BlockingQueue<WebViewTab.Request> navigations = new LinkedBlockingQueue<>();
    final BlockingQueue<String> bridge = new LinkedBlockingQueue<>();
    final BlockingQueue<String> refused = new LinkedBlockingQueue<>();
    volatile boolean override;

    @Override
    public void frame(byte[] jpeg, JSONObject metadata) {}

    @Override
    public void pageStarted(String url, String originalUrl) {
      events.add("started " + url);
      if (!originalUrl.equals(url)) events.add("original " + originalUrl);
    }

    @Override
    public void historyChanged(String url, boolean sameDocument) {}

    @Override
    public void pageFinished(String url) {
      events.add("finished " + url);
    }

    @Override
    public void progress(int percent) {}

    @Override
    public void title(String title) {
      events.add("title " + title);
    }

    @Override
    public void console(String level, String message, String source, int line) {
      events.add("console " + level + " " + message);
    }

    @Override
    public void dialog(String type, String message, String defaultPrompt, String url) {
      events.add("dialog " + type + " " + message);
      new Thread(() -> tab.answerDialog(true, "typed")).start();
    }

    @Override
    public void request(WebViewTab.Request request) {
      switch (request.kind) {
        case LOAD -> {
          if (request.resource.url.startsWith("file:///android_asset/")) {
            request.fulfill(
                200,
                "OK",
                Map.of("Content-Type", "text/html"),
                WebViewTab.utf8("<!doctype html><title>Asset</title><p>from assets"));
          } else if (request.loadBody != null) {
            request.fulfill(
                200, "OK", Map.of("Content-Type", request.loadMimeType), request.loadBody);
          } else {
            request.proceed(request.loadHeaders);
          }
        }
        case BRIDGE -> {
          bridge.add(request.postData);
          request.fulfill(
              200,
              "OK",
              Map.of("Content-Type", "application/json", "Access-Control-Allow-Origin", "*"),
              WebViewTab.utf8("{\"value\":\"from java\"}"));
        }
        case NAVIGATION -> {
          navigations.add(request);
          if (override) request.fail("Aborted");
          else request.proceed();
        }
        case RESOURCE -> {
          if (request.resource.url.startsWith("file:///android_asset/")) {
            request.fulfill(
                200,
                "OK",
                Map.of("Content-Type", "text/html"),
                WebViewTab.utf8("<!doctype html><title>Asset</title><p>from assets"));
          } else {
            request.proceed();
          }
        }
      }
    }

    @Override
    public void external(String url, boolean redirect, boolean mainFrame) {
      events.add("external " + url + (redirect ? " redirect" : ""));
    }

    @Override
    public void bridge(String payload) {
      bridge.add(payload);
    }

    @Override
    public void loadResource(String url) {}

    @Override
    public void failed(WebViewTab.Resource resource, String error) {
      events.add("failed " + resource.url + " " + error);
    }

    @Override
    public void httpError(
        WebViewTab.Resource resource, int status, String reason, String mime, JSONObject headers) {
      events.add("http " + status + " " + resource.url);
    }

    @Override
    public void closed() {
      events.add("closed");
    }

    @Override
    public void refusedCookie() {
      refused.add("refused cookie");
    }

    String await(String prefix) throws InterruptedException {
      long deadline = System.currentTimeMillis() + 10_000;
      while (System.currentTimeMillis() < deadline) {
        String event = events.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        if (event != null && event.startsWith(prefix)) return event;
      }
      throw new AssertionError("no event " + prefix);
    }
  }

  private void load(String url) throws InterruptedException {
    tab.navigate(url, new WebViewTab.Load(null, null, null));
    recorder.await("finished");
  }

  @Test
  public void aLoadReportsItsPageAndTitle() throws Exception {
    tab.navigate(base + "/", null);
    assertEquals("started " + base + "/", recorder.await("started"));
    // The page's own title is reported as its <head> is parsed (after the host, which stands in
    // until then), before the body's script logs and before the load is reported finished, as a
    // device's WebView has it.
    assertEquals("title Home", recorder.await("title Home"));
    assertEquals("console log hello 42", recorder.await("console"));
    recorder.await("finished");
    assertEquals("\"Home\"", tab.evaluate("document.title").get(5, TimeUnit.SECONDS));
    assertEquals("TestAgent/1.0 wv", tab.evaluateNow("navigator.userAgent"));
  }

  @Test
  public void evaluateReportsJsonAsEvaluateJavascriptDoes() throws Exception {
    load("about:blank");
    assertEquals("3", tab.evaluate("1 + 2").get(5, TimeUnit.SECONDS));
    assertEquals("1.5", tab.evaluate("1.5").get(5, TimeUnit.SECONDS));
    assertEquals("null", tab.evaluate("undefined").get(5, TimeUnit.SECONDS));
    assertEquals("null", tab.evaluate("throw new Error('x')").get(5, TimeUnit.SECONDS));
    assertEquals("true", tab.evaluate("true").get(5, TimeUnit.SECONDS));
    assertEquals("\"a\\\"b\"", tab.evaluate("'a\"b'").get(5, TimeUnit.SECONDS));
    assertEquals("{\"a\":[1,2]}", tab.evaluate("({a: [1, 2]})").get(5, TimeUnit.SECONDS));
    // Numbers as JSON.stringify writes them, nested or not.
    assertEquals("100000000000000000000", tab.evaluate("1e20").get(5, TimeUnit.SECONDS));
    assertEquals("1e+21", tab.evaluate("1e21").get(5, TimeUnit.SECONDS));
    assertEquals("0", tab.evaluate("-0").get(5, TimeUnit.SECONDS));
    assertEquals(
        "[1152921504606847000,1.5e-7]",
        tab.evaluate("[2 ** 60, 1.5e-7]").get(5, TimeUnit.SECONDS));
  }

  /** No viewport tag: the view's width by default, a phone browser's 980 with useWideViewPort. */
  @Test
  public void aPageLaysOutAtTheViewsWidthUnlessTheViewportIsWide() throws Exception {
    load("data:text/html,<p>no viewport tag</p>");
    assertEquals("360", tab.evaluate("window.innerWidth").get(5, TimeUnit.SECONDS));
    tab.wideViewPort(true);
    assertEquals("980", tab.evaluate("window.innerWidth").get(5, TimeUnit.SECONDS));
    tab.wideViewPort(false);
    assertEquals("360", tab.evaluate("window.innerWidth").get(5, TimeUnit.SECONDS));
  }

  @Test
  public void loadUrlSendsItsHeaders() throws Exception {
    tab.navigate(base + "/headers", new WebViewTab.Load(Map.of("X-Test", "sent"), null, null));
    recorder.await("finished");
    assertEquals("sent", tab.evaluateNow("document.title"));
  }

  @Test
  public void thePagesOwnNavigationIsPausedForTheClient() throws Exception {
    load(base + "/");
    recorder.override = true;
    tab.tap(50, 40);
    WebViewTab.Request navigation = recorder.navigations.poll(10, TimeUnit.SECONDS);
    assertNotNull("the tap's navigation reached the client", navigation);
    assertEquals(base + "/next", navigation.resource.url);
    assertTrue("a tapped link's navigation has a gesture", navigation.resource.hasGesture);
    Thread.sleep(300);
    assertEquals(base + "/", tab.url());

    recorder.override = false;
    tab.evaluateNow("location.href = '/next'");
    WebViewTab.Request scripted = recorder.navigations.poll(10, TimeUnit.SECONDS);
    assertEquals(base + "/next", scripted.resource.url);
    assertFalse("a script's navigation has no gesture", scripted.resource.hasGesture);
    assertEquals("started " + base + "/next", recorder.await("started"));
  }

  @Test
  public void anAppsSchemeIsStoppedAndReported() throws Exception {
    load(base + "/");
    tab.tap(50, 120);
    assertEquals("external myapp://cb?x=1", recorder.await("external"));
    Thread.sleep(300);
    assertEquals(base + "/", tab.url());
  }

  @Test
  public void aServersRedirectToAnAppsSchemeIsReported() throws Exception {
    load(base + "/");
    tab.evaluateNow("location.href = '/redirect'");
    assertEquals("external myapp://cb?x=2 redirect", recorder.await("external"));
  }

  @Test
  public void aCommitCarriesTheUrlItsNavigationAskedFor() throws Exception {
    // The app's load, redirected by the server.
    tab.navigate(base + "/hop", null);
    assertEquals("started " + base + "/next", recorder.await("started"));
    assertEquals("original " + base + "/hop", recorder.await("original"));
    recorder.await("finished");
    // The page's own navigation, redirected too.
    tab.evaluateNow("location.href = '/hop'");
    assertEquals("started " + base + "/next", recorder.await("started"));
    assertEquals("original " + base + "/hop", recorder.await("original"));
  }

  @Test
  public void anHttpErrorIsReported() throws Exception {
    tab.navigate(base + "/missing", null);
    assertEquals("http 404 " + base + "/missing", recorder.await("http"));
  }

  @Test
  public void aConnectionFailureIsReported() throws Exception {
    int closedPort;
    try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    tab.navigate("http://127.0.0.1:" + closedPort + "/", null);
    String failed = recorder.await("failed");
    assertTrue(failed, failed.contains("ERR_CONNECTION_REFUSED"));
  }

  @Test
  public void theJavaBridgeIsCalledBothWays() throws Exception {
    tab.addScript(
        "window.bridge = { post: (m) => "
            + WebViewTab.BRIDGE_BINDING
            + "(JSON.stringify({m})), get: () => { const x = new XMLHttpRequest();"
            + " x.open('POST', '"
            + WebViewTab.BRIDGE_PATH
            + "', false); x.send('{\"m\":\"get\"}'); return JSON.parse(x.responseText).value; } };");
    load(base + "/");
    tab.evaluateNow("bridge.post('hi')");
    assertEquals("{\"m\":\"hi\"}", recorder.bridge.poll(10, TimeUnit.SECONDS));
    assertEquals("from java", tab.evaluateNow("bridge.get()"));
    assertEquals("{\"m\":\"get\"}", recorder.bridge.poll(10, TimeUnit.SECONDS));
  }

  @Test
  public void anAssetIsServedThroughFetch() throws Exception {
    tab.navigate("file:///android_asset/index.html", null);
    recorder.await("finished");
    assertEquals("Asset", tab.evaluateNow("document.title"));
    assertEquals("file:///android_asset/index.html", tab.url());
  }

  @Test
  public void dataWithABaseUrlHasThatOrigin() throws Exception {
    tab.navigate(
        base + "/data",
        new WebViewTab.Load(
            null, WebViewTab.utf8("<!doctype html><title>Data</title>"), "text/html"));
    recorder.await("finished");
    assertEquals("Data", tab.evaluateNow("document.title"));
    assertEquals(base, tab.evaluateNow("location.origin"));
  }

  @Test
  public void anAlertIsAnswered() throws Exception {
    load("about:blank");
    tab.evaluate("alert('careful')");
    assertEquals("dialog alert careful", recorder.await("dialog"));
    assertEquals("\"typed\"", tab.evaluate("prompt('name?')").get(10, TimeUnit.SECONDS));
  }

  @Test
  public void withCookiesRefusedThePageStoresNone() throws Exception {
    long now = System.currentTimeMillis() / 1000;
    WebViewTab.clearCookies(chromium);
    WebViewTab.setCookies(
        chromium, new JSONArray().put(WebViewTab.cookieParam(base + "/", "stored=1; Path=/", now)));
    tab.acceptCookies(false);
    try {
      tab.evaluateNow("document.cookie = 'fromPage=1; path=/'");
      assertEquals("", tab.evaluateNow("document.cookie"));
      // A server's Set-Cookie is stored by Chromium before Fetch sees it: it is reported, for
      // the cookie jar to clear the context after it (SimulatorCookieManager).
      load(base + "/set-cookie");
      assertEquals("refused cookie", recorder.refused.poll(10, TimeUnit.SECONDS));
    } finally {
      tab.acceptCookies(true);
    }
    load(base + "/set-cookie");
    load(base + "/echo-cookie");
    // The page clears nothing itself (the jar does, on the report): both are sent.
    assertEquals("cookie:stored=1; fromServer=1", tab.evaluateNow("document.title"));
    WebViewTab.clearCookies(chromium);
  }

  @Test
  public void aPartitionedCookieKeepsItsPartitionThroughTheJar() throws Exception {
    // A partitioned (CHIPS) cookie, as Chromium holds one: read, held, given back.
    String site = "https://localhost/";
    JSONObject partition =
        new JSONObject().put("topLevelSite", "https://localhost").put("hasCrossSiteAncestor", false);
    WebViewTab.clearCookies(chromium);
    try {
      WebViewTab.setCookies(
          chromium,
          new JSONArray()
              .put(
                  new JSONObject()
                      .put("name", "chip")
                      .put("value", "1")
                      .put("url", site)
                      .put("secure", true)
                      .put("sameSite", "None")
                      .put("partitionKey", partition)));
    } catch (RuntimeException e) {
      assumeTrue("this Chromium takes no partitioned cookie: " + e, false);
    }
    JSONObject stored = WebViewTab.cookies(chromium).optJSONObject(0);
    assumeTrue("this Chromium kept no partition", stored != null && stored.has("partitionKey"));
    JSONObject held = WebViewTab.cookieParam(stored);
    WebViewTab.clearCookies(chromium);
    WebViewTab.setCookies(chromium, new JSONArray().put(held));
    JSONObject back = WebViewTab.cookies(chromium).optJSONObject(0);
    assertNotNull("the cookie came back", back);
    assertEquals(
        "its partition",
        stored.get("partitionKey").toString(),
        String.valueOf(back.opt("partitionKey")));
    WebViewTab.clearCookies(chromium);
  }

  @Test
  public void cookiesAreSetAndRead() throws Exception {
    long now = System.currentTimeMillis() / 1000;
    WebViewTab.clearCookies(chromium);
    WebViewTab.setCookies(
        chromium,
        new JSONArray()
            .put(WebViewTab.cookieParam(base + "/", "a=1; Path=/", now))
            .put(WebViewTab.cookieParam(base + "/", "b=2; Path=/other", now)));
    assertEquals("a=1", WebViewTab.cookieHeader(WebViewTab.cookies(chromium), base + "/", now));
    load(base + "/");
    assertEquals("a=1", tab.evaluateNow("document.cookie"));
    tab.evaluateNow("document.cookie = 'c=3; path=/'");
    Set<String> both = Set.of("a=1", "c=3");
    assertEquals(both, awaitCookies(base + "/x", now, both));
    WebViewTab.clearCookies(chromium);
    assertNull(WebViewTab.cookieHeader(WebViewTab.cookies(chromium), base + "/", now));
  }

  /**
   * The cookies [target] would be sent, once they are [expected] or after 5 s. A page's {@code
   * document.cookie} write reaches the cookie store ({@code Storage.getCookies}) from the renderer
   * asynchronously, so a read straight after it can miss the cookie on a slow machine. Two cookies
   * of one path come in the store's order, which nothing here sets (CDP gives no creation time to
   * sort by), so they are compared as a set.
   */
  private static Set<String> awaitCookies(String target, long now, Set<String> expected)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (true) {
      String header = WebViewTab.cookieHeader(WebViewTab.cookies(chromium), target, now);
      Set<String> got = header == null ? Set.of() : Set.of(header.split("; "));
      if (got.equals(expected) || System.nanoTime() > deadline) return got;
      Thread.sleep(50);
    }
  }
}
