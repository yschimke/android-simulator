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

  /**
   * While cookies are refused, the context's cookies, kept here (as {@code Storage.setCookies}
   * takes them) so the context has none to send; the app's own calls read and change these, as a
   * device's store keeps its cookies while the WebView neither sends nor accepts any. Null while
   * cookies are accepted.
   */
  private JSONArray aside;

  static synchronized SimulatorCookieManager get() {
    if (instance == null) instance = new SimulatorCookieManager();
    return instance;
  }

  /** The WebViews' context has started: it takes the cookies set until now. */
  void started(Chromium browser) {
    // One step, under the lock every cookie call takes: the early cookies are handed over (or,
    // refused, kept aside) before the context is published, so a cookie call that comes meanwhile
    // waits, and then neither finds the jar missing nor is overwritten by an older early cookie.
    // The connection's events thread never takes this lock, so waiting on Chromium here is safe.
    synchronized (early) {
      // Every WebView's page reports the shared context's start; only the first hands it the
      // early cookies. A later one must not touch the cookies kept aside while refused.
      if (live != null) return;
      long now = nowSeconds();
      JSONArray cookies = new JSONArray();
      for (String[] cookie : early) {
        try {
          cookies.put(WebViewTab.cookieParam(cookie[0], cookie[1], now));
        } catch (RuntimeException e) {
          // A URL Chromium would not take either.
        }
      }
      early.clear();
      if (!accept) {
        // Refused before the first WebView: kept aside until they are accepted.
        aside = cookies;
      } else if (cookies.length() > 0) {
        WebViewTab.setCookies(browser, cookies);
      }
      live = browser;
      Runnable hook = afterStarted;
      if (hook != null) hook.run();
    }
  }

  /** For a test: runs in {@link #started}, the context just published, the lock still held. */
  static volatile Runnable afterStarted;

  /** The cookies set aside while refused; null while accepted or before the context starts. */
  private JSONArray aside() {
    synchronized (early) {
      return live != null && !accept ? aside : null;
    }
  }

  private static long nowSeconds() {
    return System.currentTimeMillis() / 1000;
  }

  @Override
  public void setCookie(String url, String value) {
    if (url == null || value == null) return;
    Chromium browser;
    synchronized (early) {
      browser = live;
      if (browser == null) {
        early.add(new String[] {url, value});
        super.setCookie(url, value);
        return;
      }
      if (!accept) {
        // The app's own cookie is kept while the WebViews refuse cookies, for when they accept.
        try {
          JSONObject param = WebViewTab.cookieParam(url, value, nowSeconds());
          JSONArray kept = new JSONArray();
          for (int i = 0; i < aside.length(); i++) {
            JSONObject cookie = aside.optJSONObject(i);
            boolean same =
                cookie != null
                    && cookie.optString("name").equals(param.optString("name"))
                    && cookie.optString("domain").equals(param.optString("domain"))
                    && cookie.optString("path").equals(param.optString("path"));
            if (!same) kept.put(cookie);
          }
          kept.put(param);
          aside = kept;
        } catch (RuntimeException e) {
          System.err.println("webview: cannot set a cookie for " + url + ": " + e);
        }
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
    JSONArray kept = aside();
    if (kept != null) return WebViewTab.cookieHeader(kept, url, nowSeconds());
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
    JSONArray kept = aside();
    if (kept != null) return kept.length() > 0;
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
      if (aside != null) aside = new JSONArray();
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
    // Before the context starts, the cookies it will be handed are also kept here, and while
    // cookies are refused, the context's: a session cookie removed now must not come back.
    synchronized (early) {
      early.removeIf(cookie -> isSession(cookie[1]));
      if (aside != null) {
        JSONArray kept = new JSONArray();
        for (int i = 0; i < aside.length(); i++) {
          JSONObject cookie = aside.optJSONObject(i);
          if (cookie != null && cookie.has("expires")) kept.put(cookie);
        }
        aside = kept;
      }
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

  /**
   * With [accept] off, the app's WebViews neither store nor send cookies, as on a device: each
   * page drops {@code Set-Cookie} and turns {@code document.cookie} off ({@link
   * WebViewTab#acceptCookies}), and the context's cookies are set aside here, so it has none to
   * send, until cookies are accepted again.
   */
  @Override
  public void setAcceptCookie(boolean accept) {
    Chromium browser;
    JSONArray restore = null;
    synchronized (early) {
      if (this.accept == accept) return;
      this.accept = accept;
      browser = live;
      if (browser != null) {
        if (!accept) {
          JSONArray now = WebViewTab.cookies(browser);
          aside = new JSONArray();
          for (int i = 0; i < now.length(); i++) {
            JSONObject cookie = now.optJSONObject(i);
            if (cookie != null) aside.put(WebViewTab.cookieParam(cookie));
          }
        } else {
          restore = aside;
          aside = null;
        }
      }
    }
    super.setAcceptCookie(accept);
    if (browser != null) {
      // Refused: the context holds none to send. Accepted again: what it got while refused
      // (a Set-Cookie before its page cleared it) goes, and the kept cookies come back.
      WebViewTab.clearCookies(browser);
      if (accept && restore != null && restore.length() > 0) {
        WebViewTab.setCookies(browser, restore);
      }
    }
    WebViews.cookiesAccepted(accept);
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
