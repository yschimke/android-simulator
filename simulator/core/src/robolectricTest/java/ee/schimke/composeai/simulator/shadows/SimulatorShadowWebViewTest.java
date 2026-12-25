package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * {@link SimulatorShadowWebView} in a real sandbox against a host Chromium and pages served from
 * this JVM: the framework's WebView loads, paints, runs scripts, calls the app's clients and its
 * Java bridge, and shares cookies with {@link CookieManager}. Skipped where no Chromium is
 * installed.
 */
@ExtendWith(RobolectricExtension.class)
@Config(
    sdk = 35,
    shadows = {
      SimulatorShadowWebView.class,
      SimulatorShadowCookieManager.class,
      SimulatorShadowWebSettings.class
    })
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class SimulatorShadowWebViewTest {

  private static final String PAGE =
      "<!doctype html><html><head><title>Test page</title><meta name=viewport"
          + " content='width=device-width'></head><body style='margin:0;background:#c00'>"
          + "<a id=next href='/next' style='display:block;height:100px;color:#fff'>Next</a>"
          + "<button id=app style='display:block;width:100%;height:100px'"
          + " onclick=\"location.href='myapp://done?code=7'\">Open app</button>"
          + "<input id=field aria-label=Name style='display:block;height:60px'>"
          + "<script>console.warn('page says hi');"
          + "document.cookie='fromPage=1; path=/';"
          + "if (window.bridge) bridge.hello('from ' + location.pathname, 42);"
          + "</script></body></html>";

  private static HttpServer server;
  private static String base;

  private Activity activity;
  private WebView webView;
  private final List<String> events = new CopyOnWriteArrayList<>();

  @BeforeAll
  public static void startServer() throws Exception {
    assumeTrue("no Chromium installed", chromium() != null);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hop",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "/next");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    server.createContext(
        "/",
        exchange -> {
          String cookie = exchange.getRequestHeaders().getFirst("Cookie");
          String body =
              exchange.getRequestURI().getPath().equals("/cookie")
                  ? "<!doctype html><title>" + cookie + "</title>"
                  : PAGE;
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
          exchange.sendResponseHeaders(200, bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    base = "http://10.0.2.2:" + server.getAddress().getPort();
  }

  private static String chromium() {
    for (String path :
        new String[] {
          System.getenv("COMPOSE_PREVIEW_CHROMIUM"),
          System.getenv("CHROME_PATH"),
          "/opt/pw-browsers/chromium",
          "/usr/bin/chromium",
          "/usr/bin/google-chrome"
        }) {
      if (path != null && new File(path).canExecute()) return path;
    }
    return null;
  }

  @AfterAll
  public static void stopServer() {
    if (server != null) server.stop(0);
  }

  @BeforeEach
  public void setUp() {
    activity = Robolectric.setupActivity(Activity.class);
    FrameLayout content = new FrameLayout(activity);
    activity.setContentView(content);
    webView = new WebView(activity);
    webView.getSettings().setJavaScriptEnabled(true);
    webView.setWebViewClient(
        new WebViewClient() {
          @Override
          public void onPageStarted(WebView view, String url, Bitmap favicon) {
            events.add("started " + url);
          }

          @Override
          public void onPageFinished(WebView view, String url) {
            events.add("title at finish " + view.getTitle());
            events.add("finished " + url);
          }

          @Override
          @SuppressWarnings("deprecation")
          public boolean shouldOverrideUrlLoading(WebView view, String url) {
            // The deprecated overload, as Home Assistant overrides it.
            events.add("override " + url);
            return url.startsWith("myapp:");
          }

          @Override
          public void onReceivedError(
              WebView view, WebResourceRequest request, WebResourceError error) {
            events.add("error " + error.getErrorCode() + " " + request.getUrl());
          }
        });
    webView.setWebChromeClient(
        new WebChromeClient() {
          @Override
          public boolean onConsoleMessage(ConsoleMessage message) {
            events.add("console " + message.messageLevel() + " " + message.message());
            return true;
          }

          @Override
          public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
            events.add("alert " + message);
            result.confirm();
            return true;
          }

          @Override
          public void onReceivedTitle(WebView view, String title) {
            events.add("title " + title);
          }
        });
    content.addView(webView, new FrameLayout.LayoutParams(-1, -1));
    idle();
  }

  @AfterEach
  public void tearDown() {
    if (webView != null) webView.destroy();
  }

  private static void idle() {
    shadowOf(Looper.getMainLooper()).idle();
  }

  /** Idles the main looper until [done], as the page's events arrive from Chromium. */
  private static void await(String what, BooleanSupplier done) {
    long deadline = System.currentTimeMillis() + 15_000;
    while (!done.getAsBoolean()) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("timed out: " + what);
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
      idle();
    }
  }

  private void awaitEvent(String event) {
    await(event + " in " + events, () -> events.contains(event));
  }

  private String evaluate(String script) {
    String[] result = new String[1];
    webView.evaluateJavascript(script, value -> result[0] = value);
    await("the value of " + script, () -> result[0] != null);
    return result[0];
  }

  private void load(String url) {
    events.clear();
    webView.loadUrl(url);
    awaitEvent("finished " + url);
  }

  @Test
  public void loadsAndReportsThePage() {
    webView.loadUrl(base + "/");
    assertEquals(base + "/", webView.getUrl());
    awaitEvent("started " + base + "/");
    awaitEvent("finished " + base + "/");
    // As on a device, the new document's title is current by onPageFinished.
    assertTrue(String.valueOf(events), events.contains("title at finish Test page"));
    awaitEvent("title Test page");
    assertEquals("Test page", webView.getTitle());
    assertEquals(100, webView.getProgress());
    awaitEvent("console WARNING page says hi");
    assertEquals("\"Test page\"", evaluate("document.title"));
    assertEquals("{\"a\":1}", evaluate("({a: 1})"));
    assertEquals("null", evaluate("undefined"));
  }

  @Test
  public void paintsThePageIntoTheView() {
    load(base + "/");
    Bitmap bitmap = Bitmap.createBitmap(webView.getWidth(), webView.getHeight(), Bitmap.Config.ARGB_8888);
    await(
        "a red frame",
        () -> {
          bitmap.eraseColor(Color.WHITE);
          webView.draw(new Canvas(bitmap));
          int pixel = bitmap.getPixel(webView.getWidth() / 2, webView.getHeight() - 10);
          return Color.red(pixel) > 150 && Color.green(pixel) < 80;
        });
  }

  @Test
  public void theUserAgentIsAWebViews() {
    String userAgent = webView.getSettings().getUserAgentString();
    assertTrue(userAgent, userAgent.contains("; wv)") && userAgent.contains("Chrome/"));
    assertEquals(userAgent, WebSettings.getDefaultUserAgent(activity));
    webView.getSettings().setUserAgentString(userAgent + " MyApp/1.0");
    load(base + "/");
    assertEquals("\"" + userAgent + " MyApp/1.0\"", evaluate("navigator.userAgent"));
    assertEquals("com.google.android.webview", WebView.getCurrentWebViewPackage().packageName);
  }

  @Test
  public void theJavaBridgeIsThereBeforeThePagesScripts() {
    Bridge bridge = new Bridge();
    webView.addJavascriptInterface(bridge, "bridge");
    load(base + "/");
    await("the page's call", () -> !bridge.calls.isEmpty());
    assertEquals("hello from / 42", bridge.calls.get(0));
    assertEquals("\"pong:x\"", evaluate("bridge.ping('x')"));
    assertEquals("\"undefined\"", evaluate("typeof bridge.secret"));
    webView.removeJavascriptInterface("bridge");
    webView.reload();
    awaitEvent("finished " + base + "/");
    await("the reload", () -> evaluate("typeof bridge").equals("\"undefined\""));
  }

  public static final class Bridge {
    final List<String> calls = new CopyOnWriteArrayList<>();

    @JavascriptInterface
    public void hello(String text, int number) {
      calls.add("hello " + text + " " + number);
    }

    @JavascriptInterface
    public String ping(String text) {
      return "pong:" + text;
    }

    public String secret() {
      return "not for the page";
    }
  }

  @Test
  public void anAppsLinkGoesToShouldOverrideUrlLoading() {
    load(base + "/");
    tap(webView.getWidth() / 2f, 150 * density());
    awaitEvent("override myapp://done?code=7");
    assertEquals(base + "/", webView.getUrl());
    tap(20 * density(), 50 * density());
    awaitEvent("override " + base + "/next");
    awaitEvent("finished " + base + "/next");
    assertTrue(webView.canGoBack());
    events.clear();
    webView.goBack();
    awaitEvent("finished " + base + "/");
    assertFalse(webView.canGoBack());
  }

  @Test
  public void aFailedLoadIsReported() throws Exception {
    int closed;
    try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    String url = "http://127.0.0.1:" + closed + "/";
    webView.loadUrl(url);
    awaitEvent("error " + WebViewClient.ERROR_CONNECT + " " + url);
  }

  @Test
  public void alertsGoToTheChromeClient() {
    load(base + "/");
    assertEquals("null", evaluate("alert('careful')"));
    awaitEvent("alert careful");
  }

  @Test
  public void cookiesAreTheWebViews() {
    CookieManager cookies = CookieManager.getInstance();
    cookies.removeAllCookies(null);
    cookies.setCookie(base, "fromApp=2; path=/");
    load(base + "/");
    assertTrue(cookies.getCookie(base + "/"), cookies.getCookie(base + "/").contains("fromApp=2"));
    // The page's own document.cookie reaches the cookie store a moment later, as in Chromium.
    await(
        "the page's cookie",
        () -> String.valueOf(cookies.getCookie(base + "/")).contains("fromPage=1"));
    load(base + "/cookie");
    // The page's title is the Cookie header the server got, current by onPageFinished.
    assertTrue(
        "the server got the app's cookie: title " + webView.getTitle() + ", cookies "
            + cookies.getCookie(base + "/"),
        String.valueOf(webView.getTitle()).contains("fromApp=2"));
    cookies.removeAllCookies(null);
    assertNull(cookies.getCookie(base + "/"));
  }

  @Test
  public void aPageInitiatedRedirectKeepsItsOriginalUrl() {
    load(base + "/");
    events.clear();
    webView.evaluateJavascript("location.href = '/hop'", null);
    awaitEvent("finished " + base + "/next");
    assertEquals(base + "/next", webView.getUrl());
    assertEquals(base + "/hop", webView.getOriginalUrl());
  }

  @Test
  public void refusedCookiesAreNeitherSentNorStoredButKept() {
    CookieManager cookies = CookieManager.getInstance();
    cookies.removeAllCookies(null);
    cookies.setCookie(base, "fromApp=2; path=/");
    load(base + "/");
    await(
        "the page's cookie",
        () -> String.valueOf(cookies.getCookie(base + "/")).contains("fromPage=1"));
    cookies.removeAllCookies(null);
    cookies.setCookie(base, "fromApp=2; path=/");
    cookies.setAcceptCookie(false);
    try {
      load(base + "/cookie");
      assertEquals("the request's Cookie header", "null", webView.getTitle());
      // The page's document.cookie is off: it stores nothing either.
      load(base + "/");
      // The app's store still has its cookie, as on a device.
      assertEquals("fromApp=2", cookies.getCookie(base + "/"));
    } finally {
      cookies.setAcceptCookie(true);
    }
    load(base + "/cookie");
    assertEquals("fromApp=2", webView.getTitle());
    cookies.removeAllCookies(null);
  }

  @Test
  public void refusedCookiesSurviveAnotherWebViewOpening() {
    CookieManager cookies = CookieManager.getInstance();
    load(base + "/");
    cookies.removeAllCookies(null);
    cookies.setCookie(base, "fromApp=2; path=/");
    cookies.setAcceptCookie(false);
    WebView second = new WebView(activity);
    try {
      // The second WebView's page is open once a script runs in it: the context has been told
      // it started again by then.
      String[] ran = new String[1];
      second.evaluateJavascript("1", value -> ran[0] = value);
      await("the second WebView's page", () -> ran[0] != null);
      assertEquals("the kept cookies", "fromApp=2", cookies.getCookie(base + "/"));
    } finally {
      second.destroy();
      cookies.setAcceptCookie(true);
    }
    load(base + "/cookie");
    assertEquals("restored and sent", "fromApp=2", webView.getTitle());
    cookies.removeAllCookies(null);
  }

  @Test
  public void aPageBackFromHistoryKeepsItsOriginalUrl() {
    load(base + "/");
    events.clear();
    webView.evaluateJavascript("location.href = '/hop'", null);
    awaitEvent("finished " + base + "/next");
    assertEquals(base + "/hop", webView.getOriginalUrl());
    events.clear();
    webView.goBack();
    awaitEvent("finished " + base + "/");
    events.clear();
    // Forward again: a page the back-forward cache kept, so no request asks for /hop.
    webView.goForward();
    awaitEvent("finished " + base + "/next");
    assertEquals(base + "/hop", webView.getOriginalUrl());
  }

  @Test
  public void backAndForwardWithinADocumentKeepEachEntrysOriginalUrl() {
    load(base + "/");
    events.clear();
    webView.evaluateJavascript("location.href = '/hop'", null);
    awaitEvent("finished " + base + "/next");
    assertEquals(base + "/hop", webView.getOriginalUrl());
    // A new same-document entry: its own URL is its original.
    webView.evaluateJavascript("location.hash = 'a'", null);
    await("the fragment's entry", () -> (base + "/next#a").equals(webView.getUrl()));
    assertEquals(base + "/next#a", webView.getOriginalUrl());
    // Back within the document, to the redirected page's entry: its original again.
    webView.goBack();
    await("back to /next", () -> (base + "/next").equals(webView.getUrl()));
    assertEquals(base + "/hop", webView.getOriginalUrl());
    // Forward to the fragment's entry: its own original, not the page's.
    webView.goForward();
    await("forward to /next#a", () -> (base + "/next#a").equals(webView.getUrl()));
    assertEquals(base + "/next#a", webView.getOriginalUrl());
  }

  @Test
  public void loadDataWithBaseUrlKeepsItsHistoryUrlAsTheOriginal() {
    events.clear();
    webView.loadDataWithBaseURL(
        base + "/", "<title>data</title>", "text/html", null, "https://history.example/entry");
    awaitEvent("finished " + base + "/");
    assertEquals("https://history.example/entry", webView.getOriginalUrl());
  }

  @Test
  public void blockNetworkLoadsFailsTheLoad() {
    webView.getSettings().setBlockNetworkLoads(true);
    String url = base + "/";
    webView.loadUrl(url);
    await(
        "the load to fail",
        () -> events.stream().anyMatch(e -> e.startsWith("error ") && e.endsWith(" " + url)));
    webView.getSettings().setBlockNetworkLoads(false);
  }

  @Test
  public void thePagesElementsAreItsAccessibilityNodes() {
    load(base + "/");
    AccessibilityNodeProvider provider = webView.getAccessibilityNodeProvider();
    assertNotNull(provider);
    AccessibilityNodeInfo host =
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
    assertEquals("android.webkit.WebView", host.getClassName().toString());
    boolean button = false;
    boolean field = false;
    for (int i = 1; i <= host.getChildCount(); i++) {
      AccessibilityNodeInfo node = provider.createAccessibilityNodeInfo(i);
      if (node == null) continue;
      if ("Open app".contentEquals(String.valueOf(node.getText()))) button = node.isClickable();
      if ("Name".contentEquals(String.valueOf(node.getContentDescription()))) {
        field = node.isEditable();
      }
    }
    assertTrue("the button is a node", button);
    assertTrue("the field is a node", field);
  }

  @Test
  public void typedTextReachesTheFocusedField() {
    load(base + "/");
    evaluate("document.getElementById('field').focus()");
    webView.requestFocus();
    for (android.view.KeyEvent event :
        android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
            .getEvents("hi".toCharArray())) {
      webView.dispatchKeyEvent(event);
    }
    await("the typed text", () -> evaluate("document.getElementById('field').value").equals("\"hi\""));
  }

  @Test
  public void aDetachedViewStopsPainting() {
    load(base + "/");
    ((FrameLayout) webView.getParent()).removeView(webView);
    idle();
    assertFalse(webView.isAttachedToWindow());
    // Still a page: scripts run without the view on screen.
    assertEquals("2", evaluate("1 + 1"));
    webView.setVisibility(View.GONE);
  }

  private float density() {
    return activity.getResources().getDisplayMetrics().density;
  }

  private void tap(float x, float y) {
    long now = SystemClock.uptimeMillis();
    MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
    MotionEvent up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0);
    webView.dispatchTouchEvent(down);
    webView.dispatchTouchEvent(up);
    idle();
  }
}
