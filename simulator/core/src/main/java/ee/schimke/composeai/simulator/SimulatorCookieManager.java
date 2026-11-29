package ee.schimke.composeai.simulator;

import android.os.Handler;
import android.os.Looper;
import android.webkit.RoboCookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import ee.schimke.composeai.chromium.Chromium;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code CookieManager.getInstance()}: the cookies of the app's WebViews, which are the Chromium
 * browser context's they share ({@link WebViewTab#context}), so a cookie the app sets reaches the
 * page and one the page sets ({@code Set-Cookie}, {@code document.cookie}) reads back here.
 *
 * <p>The app's cookies are in one of two places, never both: Chromium's context while it has
 * started and cookies are accepted, else {@link #held}, a store of its own keyed as a browser keys
 * cookies (name, domain, path), where a later write replaces an earlier one and an expired one
 * deletes it, as in Chromium. Before the first WebView starts the context they wait there; while
 * cookies are refused ({@code setAcceptCookie(false)}) they are kept there and the context holds
 * none, so pages send none, as on a device, while the app's own calls still read and change them.
 * Each transition (the start, refusing, accepting) moves them whole from one place to the other,
 * so it never changes what the app sees.
 *
 * <p>Every operation, its Chromium calls included, runs under one lock. Those calls are the
 * browser's ({@code Storage.*}), whose answers do not wait on the connection's events thread, and
 * that thread never takes the lock: what a page reports (a cookie set while refused) is handed to
 * this class's own thread ({@link #refusedCookieArrived}).
 */
final class SimulatorCookieManager extends RoboCookieManager {

  private static SimulatorCookieManager instance;

  private final Handler main = new Handler(Looper.getMainLooper());

  /** Guards every field below and every call into Chromium's cookies. */
  private final Object lock = new Object();

  /** The app's cookies while the context does not hold them, by {@link #key}. */
  private final Map<String, JSONObject> held = new LinkedHashMap<>();

  private Chromium live;
  private volatile boolean accept = true;

  /** Runs what pages report, off the connection's events thread. */
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread thread = new Thread(r, "webview-cookies");
            thread.setDaemon(true);
            return thread;
          });

  static synchronized SimulatorCookieManager get() {
    if (instance == null) instance = new SimulatorCookieManager();
    return instance;
  }

  /** For a test: runs in {@link #started}, the context just published, the lock still held. */
  static volatile Runnable afterStarted;

  /** For a test: runs in {@code setAcceptCookie(true)}, mid-transition, the lock still held. */
  static volatile Runnable duringAccept;

  private static long nowSeconds() {
    return System.currentTimeMillis() / 1000;
  }

  /** Where the cookies are: Chromium's context, or {@link #held}. Under the lock. */
  private boolean holding() {
    return live == null || !accept;
  }

  /** A browser's key for a cookie: its name, its domain (host-only or not) and its path. */
  static String key(JSONObject cookie) {
    String domain = cookie.optString("domain").toLowerCase(Locale.ROOT);
    if (domain.startsWith(".")) domain = domain.substring(1);
    return cookie.optString("name") + "\n" + domain + "\n" + cookie.optString("path", "/");
  }

  private static boolean expired(JSONObject cookie, long now) {
    return cookie.has("expires") && cookie.optDouble("expires") <= now;
  }

  /** [cookie] into {@link #held}: it replaces its key's, or, expired, deletes it. */
  private void hold(JSONObject cookie, long now) {
    String key = key(cookie);
    held.remove(key);
    if (!expired(cookie, now)) held.put(key, cookie);
  }

  private JSONArray heldCookies(long now) {
    JSONArray cookies = new JSONArray();
    for (Iterator<JSONObject> it = held.values().iterator(); it.hasNext(); ) {
      JSONObject cookie = it.next();
      if (expired(cookie, now)) it.remove();
      else cookies.put(cookie);
    }
    return cookies;
  }

  /** The WebViews' context has started: it takes the app's cookies, if they are accepted. */
  void started(Chromium browser) {
    synchronized (lock) {
      // Every WebView's page reports the shared context's start; only the first counts.
      if (live != null) return;
      if (accept) {
        JSONArray cookies = heldCookies(nowSeconds());
        if (cookies.length() > 0) WebViewTab.setCookies(browser, cookies);
        held.clear();
      }
      live = browser;
      Runnable hook = afterStarted;
      if (hook != null) hook.run();
    }
  }

  @Override
  public void setCookie(String url, String value) {
    if (url == null || value == null) return;
    synchronized (lock) {
      JSONObject cookie;
      try {
        cookie = WebViewTab.cookieParam(url, value, nowSeconds());
      } catch (RuntimeException e) {
        System.err.println("webview: cannot set a cookie for " + url + ": " + e);
        return;
      }
      if (holding()) {
        hold(cookie, nowSeconds());
      } else {
        WebViewTab.setCookies(live, new JSONArray().put(cookie));
      }
    }
  }

  @Override
  public void setCookie(String url, String value, ValueCallback<Boolean> callback) {
    setCookie(url, value);
    if (callback != null) main.post(() -> callback.onReceiveValue(true));
  }

  @Override
  public String getCookie(String url) {
    synchronized (lock) {
      long now = nowSeconds();
      try {
        return WebViewTab.cookieHeader(
            holding() ? heldCookies(now) : WebViewTab.cookies(live), url, now);
      } catch (RuntimeException e) {
        return null;
      }
    }
  }

  @Override
  public String getCookie(String url, boolean privateBrowsing) {
    return getCookie(url);
  }

  @Override
  public boolean hasCookies() {
    synchronized (lock) {
      return (holding() ? heldCookies(nowSeconds()) : WebViewTab.cookies(live)).length() > 0;
    }
  }

  @Override
  public boolean hasCookies(boolean privateBrowsing) {
    return hasCookies();
  }

  @Override
  public void removeAllCookie() {
    synchronized (lock) {
      held.clear();
      if (live != null) WebViewTab.clearCookies(live);
    }
  }

  @Override
  public void removeAllCookies(ValueCallback<Boolean> callback) {
    boolean had;
    synchronized (lock) {
      had = hasCookies();
      removeAllCookie();
    }
    if (callback != null) main.post(() -> callback.onReceiveValue(had));
  }

  @Override
  public void removeSessionCookie() {
    synchronized (lock) {
      held.values().removeIf(cookie -> !cookie.has("expires"));
      if (holding()) return;
      JSONArray all = WebViewTab.cookies(live);
      JSONArray kept = new JSONArray();
      for (int i = 0; i < all.length(); i++) {
        JSONObject cookie = all.optJSONObject(i);
        if (cookie == null) continue;
        JSONObject param = WebViewTab.cookieParam(cookie);
        if (param.has("expires")) kept.put(param);
      }
      WebViewTab.clearCookies(live);
      if (kept.length() > 0) WebViewTab.setCookies(live, kept);
    }
  }

  @Override
  public void removeSessionCookies(ValueCallback<Boolean> callback) {
    removeSessionCookie();
    if (callback != null) main.post(() -> callback.onReceiveValue(true));
  }

  /** Whether {@code Set-Cookie} [value] has no {@code Expires} or {@code Max-Age}. */
  static boolean isSession(String value) {
    for (String attribute : value.split(";")) {
      String name = attribute.trim().toLowerCase(Locale.ROOT);
      if (name.startsWith("expires=") || name.startsWith("max-age=")) return false;
    }
    return true;
  }

  @Override
  public void removeExpiredCookie() {
    synchronized (lock) {
      heldCookies(nowSeconds());
    }
  }

  /**
   * With [accept] off, the app's WebViews neither keep nor send cookies, as on a device: the
   * context's cookies move to {@link #held} and the context is left with none, and each page turns
   * {@code document.cookie} off ({@link WebViewTab#acceptCookies}). Accepted again, the context
   * drops what it got meanwhile and takes the held cookies back.
   */
  @Override
  public void setAcceptCookie(boolean accept) {
    synchronized (lock) {
      if (this.accept == accept) return;
      if (live != null) {
        long now = nowSeconds();
        if (!accept) {
          JSONArray cookies = WebViewTab.cookies(live);
          for (int i = 0; i < cookies.length(); i++) {
            JSONObject cookie = cookies.optJSONObject(i);
            if (cookie != null) hold(WebViewTab.cookieParam(cookie), now);
          }
          WebViewTab.clearCookies(live);
        } else {
          WebViewTab.clearCookies(live);
          Runnable hook = duringAccept;
          if (hook != null) hook.run();
          JSONArray cookies = heldCookies(now);
          if (cookies.length() > 0) WebViewTab.setCookies(live, cookies);
          held.clear();
        }
      }
      this.accept = accept;
      WebViews.cookiesAccepted(accept);
    }
  }

  @Override
  public boolean acceptCookie() {
    return accept;
  }

  /**
   * A page got a cookie while cookies are refused (Chromium keeps a {@code Set-Cookie} before
   * DevTools sees the response): the context is cleared again, on this class's own thread, if
   * cookies are still refused by then. Called on the connection's events thread; never waits.
   */
  void refusedCookieArrived() {
    worker.execute(
        () -> {
          synchronized (lock) {
            if (live != null && !accept) WebViewTab.clearCookies(live);
          }
        });
  }

  @Override
  public void flush() {
    // The context keeps them for as long as the simulator runs.
  }

  @Override
  public void setAcceptThirdPartyCookies(WebView webview, boolean accept) {
    super.setAcceptThirdPartyCookies(webview, accept);
  }
}
