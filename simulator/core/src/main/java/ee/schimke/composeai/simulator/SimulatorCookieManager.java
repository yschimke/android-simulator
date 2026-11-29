package ee.schimke.composeai.simulator;

import ee.schimke.composeai.chromium.Chromium;
import android.os.Handler;
import android.os.Looper;
import android.webkit.RoboCookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code CookieManager.getInstance()}: the cookies of the app's WebViews, which are the Chromium
 * browser context's they share ({@link WebViewTab#context}), so a cookie the app sets reaches the
 * page and one the page sets ({@code Set-Cookie}, {@code document.cookie}) reads back here. Until
 * the app's first WebView starts that context, cookies are kept in memory (Robolectric's store) and
 * handed to it when it starts, so an app that sets its cookies before it shows a page still sends
 * them.
 */
final class SimulatorCookieManager extends RoboCookieManager {

  private static SimulatorCookieManager instance;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final List<String[]> early = new ArrayList<>();
  private volatile Chromium live;
  private volatile boolean accept = true;

  static synchronized SimulatorCookieManager get() {
    if (instance == null) instance = new SimulatorCookieManager();
    return instance;
  }

  /** The WebViews' context has started: it takes the cookies set until now. */
  void started(Chromium browser) {
    List<String[]> pending;
    synchronized (early) {
      pending = new ArrayList<>(early);
      early.clear();
      live = browser;
    }
    long now = nowSeconds();
    JSONArray cookies = new JSONArray();
    for (String[] cookie : pending) {
      try {
        cookies.put(WebViewTab.cookieParam(cookie[0], cookie[1], now));
      } catch (RuntimeException e) {
        // A URL Chromium would not take either.
      }
    }
    if (cookies.length() > 0) WebViewTab.setCookies(browser, cookies);
  }

  private static long nowSeconds() {
    return System.currentTimeMillis() / 1000;
  }

  @Override
  public void setCookie(String url, String value) {
    if (!acceptCookie() || url == null || value == null) return;
    Chromium browser;
    synchronized (early) {
      browser = live;
      if (browser == null) {
        early.add(new String[] {url, value});
        super.setCookie(url, value);
        return;
      }
    }
    try {
      WebViewTab.setCookies(
          browser, new JSONArray().put(WebViewTab.cookieParam(url, value, nowSeconds())));
    } catch (RuntimeException e) {
      System.err.println("webview: cannot set a cookie for " + url + ": " + e);
    }
  }

  @Override
  public void setCookie(String url, String value, ValueCallback<Boolean> callback) {
    setCookie(url, value);
    if (callback != null) main.post(() -> callback.onReceiveValue(true));
  }

  @Override
  public String getCookie(String url) {
    Chromium browser = live;
    if (browser == null) return super.getCookie(url);
    try {
      return WebViewTab.cookieHeader(WebViewTab.cookies(browser), url, nowSeconds());
    } catch (RuntimeException e) {
      return null;
    }
  }

  @Override
  public String getCookie(String url, boolean privateBrowsing) {
    return getCookie(url);
  }

  @Override
  public boolean hasCookies() {
    Chromium browser = live;
    if (browser == null) return super.hasCookies();
    return WebViewTab.cookies(browser).length() > 0;
  }

  @Override
  public boolean hasCookies(boolean privateBrowsing) {
    return hasCookies();
  }

  @Override
  public void removeAllCookie() {
    synchronized (early) {
      early.clear();
    }
    super.removeAllCookie();
    Chromium browser = live;
    if (browser != null) WebViewTab.clearCookies(browser);
  }

  @Override
  public void removeAllCookies(ValueCallback<Boolean> callback) {
    boolean had = hasCookies();
    removeAllCookie();
    if (callback != null) main.post(() -> callback.onReceiveValue(had));
  }

  @Override
  public void removeSessionCookie() {
    // Before the context starts, the cookies it will be handed are also kept here: a session
    // cookie removed now must not reach it.
    synchronized (early) {
      early.removeIf(cookie -> isSession(cookie[1]));
    }
    super.removeSessionCookie();
    Chromium browser = live;
    if (browser == null) return;
    JSONArray all = WebViewTab.cookies(browser);
    JSONArray kept = new JSONArray();
    for (int i = 0; i < all.length(); i++) {
      JSONObject cookie = all.optJSONObject(i);
      if (cookie == null || cookie.optBoolean("session")) continue;
      JSONObject param = new JSONObject();
      for (String key :
          new String[] {
            "name", "value", "domain", "path", "secure", "httpOnly", "sameSite", "expires"
          }) {
        if (cookie.has(key)) {
          try {
            param.put(key, cookie.get(key));
          } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
          }
        }
      }
      kept.put(param);
    }
    WebViewTab.clearCookies(browser);
    if (kept.length() > 0) WebViewTab.setCookies(browser, kept);
  }

  @Override
  public void removeSessionCookies(ValueCallback<Boolean> callback) {
    removeSessionCookie();
    if (callback != null) main.post(() -> callback.onReceiveValue(true));
  }

  /** Whether {@code Set-Cookie} [value] has no {@code Expires} or {@code Max-Age}. */
  static boolean isSession(String value) {
    for (String attribute : value.split(";")) {
      String name = attribute.trim().toLowerCase(java.util.Locale.ROOT);
      if (name.startsWith("expires=") || name.startsWith("max-age=")) return false;
    }
    return true;
  }

  @Override
  public void removeExpiredCookie() {
    super.removeExpiredCookie();
  }

  @Override
  public void setAcceptCookie(boolean accept) {
    this.accept = accept;
    super.setAcceptCookie(accept);
  }

  @Override
  public boolean acceptCookie() {
    return accept;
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
