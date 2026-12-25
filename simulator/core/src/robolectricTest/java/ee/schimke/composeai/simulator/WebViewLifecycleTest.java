package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.os.Looper;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import ee.schimke.composeai.chromium.Chromium;
import android.widget.FrameLayout;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCookieManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowWebSettings;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowWebView;
import java.io.File;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * A WebView's page over the view's life: painted only while the view is on screen, closed by
 * {@code destroy()}, and closed too when the app lets go of the view without it (as Home Assistant
 * Companion's onboarding does), so it costs no Chromium renderer after. Skipped without Chromium.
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
public class WebViewLifecycleTest {

  @BeforeAll
  public static void needsChromium() {
    boolean found = false;
    for (String path :
        new String[] {
          System.getenv("COMPOSE_PREVIEW_CHROMIUM"),
          System.getenv("CHROME_PATH"),
          "/opt/pw-browsers/chromium",
          "/usr/bin/chromium",
          "/usr/bin/google-chrome"
        }) {
      if (path != null && new File(path).canExecute()) found = true;
    }
    assumeTrue("no Chromium installed", found);
  }

  private static void await(String what, BooleanSupplier done) {
    long deadline = System.currentTimeMillis() + 20_000;
    while (!done.getAsBoolean()) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("timed out: " + what);
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
      shadowOf(Looper.getMainLooper()).idle();
    }
  }

  private static JSONArray pages() {
    try {
      return WebViews.command(new JSONObject()).getJSONArray("tabs");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static JSONObject page(int id) {
    JSONArray pages = pages();
    for (int i = 0; i < pages.length(); i++) {
      if (pages.optJSONObject(i).optInt("tab") == id) return pages.optJSONObject(i);
    }
    return null;
  }

  private static int newest() {
    JSONArray pages = pages();
    return pages.optJSONObject(pages.length() - 1).optInt("tab");
  }

  @Test
  public void onlyAViewOnScreenIsPainted() {
    Activity activity = Robolectric.setupActivity(Activity.class);
    FrameLayout content = new FrameLayout(activity);
    activity.setContentView(content);
    WebView webView = new WebView(activity);
    int id = newest();
    content.addView(webView, new FrameLayout.LayoutParams(-1, -1));
    shadowOf(Looper.getMainLooper()).idle();
    assertTrue(page(id).optBoolean("shown"));
    content.removeView(webView);
    shadowOf(Looper.getMainLooper()).idle();
    assertFalse(page(id).optBoolean("attached"));
    assertFalse(page(id).optBoolean("shown"));
    webView.destroy();
    assertEquals(null, page(id));
  }

  @Test
  public void aWebViewTheAppDropsClosesItsPage() {
    Activity activity = Robolectric.setupActivity(Activity.class);
    int id = drop(activity);
    await(
        "the dropped WebView's page to close",
        () -> {
          System.gc();
          return page(id) == null;
        });
  }

  /** A WebView on screen whose finished loads go to [finished]. */
  private static WebView shown(List<String> finished) {
    Activity activity = Robolectric.setupActivity(Activity.class);
    FrameLayout content = new FrameLayout(activity);
    activity.setContentView(content);
    WebView webView = new WebView(activity);
    webView.setWebViewClient(
        new WebViewClient() {
          @Override
          public void onPageFinished(WebView view, String url) {
            finished.add(url);
          }
        });
    content.addView(webView, new FrameLayout.LayoutParams(-1, -1));
    return webView;
  }

  private static void load(WebView webView, List<String> finished, String html) {
    int before = finished.size();
    webView.loadData(html, "text/html", null);
    await("the page to load", () -> finished.size() > before);
  }

  @Test
  public void javaScriptIsOffUntilTheAppTurnsItOn() {
    List<String> finished = new CopyOnWriteArrayList<>();
    WebView webView = shown(finished);
    String page = "<title>static</title><script>document.title = 'ran'</script>";
    load(webView, finished, page);
    assertEquals("the page's script ran with JavaScript off", "static", webView.getTitle());
    webView.getSettings().setJavaScriptEnabled(true);
    load(webView, finished, page);
    assertEquals("ran", webView.getTitle());
    webView.destroy();
  }

  @Test
  public void clearHistoryLeavesOnlyTheCurrentEntry() {
    List<String> finished = new CopyOnWriteArrayList<>();
    WebView webView = shown(finished);
    load(webView, finished, "<title>one</title>");
    load(webView, finished, "<title>two</title>");
    await("canGoBack after two pages", webView::canGoBack);
    webView.clearHistory();
    await("canGoBack false after clearHistory", () -> !webView.canGoBack());
    assertFalse(webView.canGoForward());
    assertEquals(1, webView.copyBackForwardList().getSize());
    webView.destroy();
  }

  @Test
  public void aSessionCookieRemovedBeforeTheContextStartsNeverReachesIt() throws Exception {
    // A cookie manager whose context has not started, as an app's before its first WebView.
    SimulatorCookieManager cookies = new SimulatorCookieManager();
    String site = "http://cookies.test/";
    cookies.setCookie(site, "session=1; path=/");
    cookies.setCookie(site, "kept=2; Max-Age=3600; path=/");
    cookies.removeSessionCookies(null);
    Chromium browser = WebViews.chromium();
    WebViewTab.clearCookies(browser);
    cookies.started(browser);
    long now = System.currentTimeMillis() / 1000;
    String sent = WebViewTab.cookieHeader(WebViewTab.cookies(browser), site, now);
    assertEquals("the context's cookies for " + site, "kept=2", sent);
    WebViewTab.clearCookies(browser);
  }

  @Test
  public void aCookieSetWhileTheContextStartsIsKept() throws Exception {
    // Refused cookies, and an app thread setting one just as the context is published.
    SimulatorCookieManager cookies = new SimulatorCookieManager();
    cookies.setAcceptCookie(false);
    Chromium browser = WebViews.chromium();
    Thread[] writer = new Thread[1];
    SimulatorCookieManager.afterStarted =
        () -> {
          writer[0] = new Thread(() -> cookies.setCookie("http://race.test/", "raced=1; path=/"));
          writer[0].start();
          try {
            // Long enough for a write that does not wait for the start to happen now.
            writer[0].join(300);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    try {
      cookies.started(browser);
    } finally {
      SimulatorCookieManager.afterStarted = null;
    }
    writer[0].join(5_000);
    try {
      assertEquals("the cookie set during the start", "raced=1", cookies.getCookie("http://race.test/"));
    } finally {
      cookies.setAcceptCookie(true);
      WebViewTab.clearCookies(browser);
    }
  }

  @Test
  public void aCookieWrittenTwiceBeforeTheStartIsTheLatestOnly() {
    SimulatorCookieManager cookies = new SimulatorCookieManager();
    String site = "http://twice.test/";
    cookies.setCookie(site, "token=old; path=/");
    cookies.setCookie(site, "token=new; path=/");
    cookies.setAcceptCookie(false);
    Chromium browser = WebViews.chromium();
    try {
      cookies.started(browser);
      assertEquals("token=new", cookies.getCookie(site));
    } finally {
      cookies.setAcceptCookie(true);
    }
    // Accepted, the context has the latest one only.
    long now = System.currentTimeMillis() / 1000;
    assertEquals(
        "token=new", WebViewTab.cookieHeader(WebViewTab.cookies(browser), site, now));
    WebViewTab.clearCookies(browser);
  }

  @Test
  public void anExpiredWriteBeforeTheStartDeletesTheCookie() {
    SimulatorCookieManager cookies = new SimulatorCookieManager();
    String site = "http://expired.test/";
    cookies.setCookie(site, "gone=1; path=/");
    cookies.setCookie(site, "kept=1; path=/");
    cookies.setCookie(site, "gone=1; path=/; Max-Age=0");
    cookies.setAcceptCookie(false);
    Chromium browser = WebViews.chromium();
    try {
      cookies.started(browser);
      assertEquals("kept=1", cookies.getCookie(site));
    } finally {
      cookies.setAcceptCookie(true);
      WebViewTab.clearCookies(browser);
    }
  }

  @Test
  public void aCookieSetWhileCookiesAreAcceptedAgainIsKept() throws Exception {
    SimulatorCookieManager cookies = new SimulatorCookieManager();
    Chromium browser = WebViews.chromium();
    WebViewTab.clearCookies(browser);
    cookies.started(browser);
    String site = "http://accept.test/";
    cookies.setCookie(site, "before=1; path=/");
    cookies.setAcceptCookie(false);
    Thread[] writer = new Thread[1];
    SimulatorCookieManager.duringAccept =
        () -> {
          writer[0] = new Thread(() -> cookies.setCookie(site, "raced=1; path=/"));
          writer[0].start();
          try {
            // Long enough for a write that does not wait for the transition to happen now.
            writer[0].join(300);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    try {
      cookies.setAcceptCookie(true);
    } finally {
      SimulatorCookieManager.duringAccept = null;
    }
    writer[0].join(5_000);
    try {
      assertEquals("before=1; raced=1", cookies.getCookie(site));
    } finally {
      WebViewTab.clearCookies(browser);
    }
  }

  /** A WebView made, loaded and let go of; its id. */
  private static int drop(Activity activity) {
    WebView webView = new WebView(activity);
    webView.loadUrl("about:blank");
    shadowOf(Looper.getMainLooper()).idle();
    return newest();
  }
}
