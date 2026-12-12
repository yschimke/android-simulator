package ee.schimke.composeai.simulator;

import ee.schimke.composeai.chromium.Chromium;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import java.lang.reflect.Field;
import org.chromium.support_lib_glue.SupportLibReflectionUtil;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.util.ReflectionHelpers;

/**
 * The device's WebView, backed by the host Chromium the device browser uses ({@link Chromium}):
 * {@code android.webkit.WebView} with a provider of the simulator's ({@link
 * WebViewProviderHandler}), one Chromium page per view ({@link WebViewTab}), all of them in one
 * browser context of their own. The framework's {@code WebViewFactory} is given a factory of the
 * simulator's, so {@code CookieManager.getInstance()}, {@code WebSettings.getDefaultUserAgent} and
 * {@code WebView.getCurrentWebViewPackage} (a {@code com.google.android.webview} of Chromium's
 * version) answer as on a device.
 *
 * <p>androidx.webkit finds no support library glue in that package, so {@code
 * WebViewFeature.isFeatureSupported} reports every feature that needs it ({@code
 * WEB_MESSAGE_LISTENER}, {@code DOCUMENT_START_SCRIPT}, …) as unsupported and the app falls back,
 * as with an old WebView.
 *
 * <p>Each {@code webview} event carries the page's {@code id} and an {@code op}: {@code open},
 * {@code navigate}, {@code loaded}, {@code title}, {@code override} (a navigation the {@code
 * WebViewClient} was asked about, and whether it took it), {@code console}, {@code dialog}, {@code
 * error}, {@code crashed} and {@code closed}. Without a Chromium, a WebView draws and loads nothing,
 * as Robolectric's does, and one {@code error} event says why.
 */
public final class WebViews {

  static final String WEBVIEW_PACKAGE = "com.google.android.webview";


  private static Protocol protocol;
  /** The WebViews, weakly: one the app lets go of is collected, as on a device. */
  private static final List<java.lang.ref.WeakReference<WebViewProviderHandler>> open =
      new CopyOnWriteArrayList<>();
  private static int nextId = 1;
  private static Chromium chromium;
  private static String unavailable;
  private static Object factory;
  private static PackageInfo packageInfo;

  private WebViews() {}

  /** Whether WebViews are Chromium's in this run ({@link WebViewMode}); else Robolectric's own. */
  public static boolean enabled() {
    return WebViewMode.enabled();
  }

  /** The control channel the {@code webview} events go to. */
  static void install(Protocol channel) {
    protocol = channel;
    installFactory();
  }

  /** The engine, started on first use; null, said once, when there is none. */
  static synchronized Chromium chromium() {
    if (chromium != null && chromium.process.isAlive() && chromium.cdp.isOpen()) return chromium;
    if (unavailable != null) return null;
    try {
      chromium = Chromium.shared();
      return chromium;
    } catch (Exception | LinkageError e) {
      unavailable = String.valueOf(e.getMessage());
      String notice =
          "WebView has no engine, so its pages load and draw nothing: "
              + unavailable
              + ". Install Chromium or Chrome (on PATH), or set COMPOSE_PREVIEW_CHROMIUM to one.";
      System.err.println("webview: " + notice);
      JSONObject body = new JSONObject();
      put(body, "error", notice);
      event("error", body);
      return null;
    }
  }

  /** The engine if it has started, without starting it. */
  static synchronized Chromium startedChromium() {
    return chromium;
  }

  /** The provider of a new [view] (from {@code WebView.ensureProviderCreated}). */
  public static Object provider(WebView view) {
    installFactory();
    int id;
    synchronized (WebViews.class) {
      id = nextId++;
    }
    return new WebViewProviderHandler(view, id).provider;
  }

  static void opened(WebViewProviderHandler page) {
    open.add(new java.lang.ref.WeakReference<>(page));
    JSONObject body = page.describe();
    put(body, "engine", startedChromium() != null);
    put(body, "class", page.view.getClass().getName());
    event("open", body);
  }

  static void closed(WebViewProviderHandler page) {
    open.removeIf(ref -> ref.get() == null || ref.get() == page);
  }

  /** The open WebViews, oldest first. */
  private static List<WebViewProviderHandler> pages() {
    open.removeIf(ref -> ref.get() == null);
    List<WebViewProviderHandler> pages = new java.util.ArrayList<>();
    for (java.lang.ref.WeakReference<WebViewProviderHandler> ref : open) {
      WebViewProviderHandler page = ref.get();
      if (page != null) pages.add(page);
    }
    return pages;
  }

  /** {@code CookieManager.setAcceptCookie}: every open page stores cookies, or none. */
  static void cookiesAccepted(boolean accept) {
    for (WebViewProviderHandler page : pages()) page.acceptCookies(accept);
  }

  /** WebView [id] was collected without {@code destroy()}: its page has closed. */
  static void collected(int id) {
    JSONObject body = new JSONObject();
    put(body, "tab", id);
    put(body, "collected", true);
    event("closed", body);
  }

  static void event(String op, JSONObject body) {
    put(body, "op", op);
    Protocol channel = protocol;
    if (channel != null) channel.event("webview", body);
  }

  /**
   * The {@code webview} command: the open pages; with {@code eval}, a script's value in one ({@code
   * tab}, else the newest on screen, else the newest), as {@code evaluateJavascript} reports it.
   */
  static JSONObject command(JSONObject c) throws Exception {
    if (c.has("eval")) {
      WebViewProviderHandler page = page(c.optInt("tab", -1));
      String value = page.evaluateNow(c.getString("eval"), c.optLong("timeoutMs", 10_000));
      JSONObject result = page.describe();
      result.put("result", value);
      return result;
    }
    JSONArray pages = new JSONArray();
    for (WebViewProviderHandler page : pages()) pages.put(page.state());
    JSONObject state = new JSONObject().put("tabs", pages).put("pages", pages);
    state.put("available", unavailable == null);
    if (unavailable != null) state.put("error", unavailable);
    return state;
  }

  /**
   * WebView [id]; without one, the newest on screen, so an app that keeps a WebView per tab (or a
   * hidden one it made later) is read where a person is looking; else the newest.
   */
  private static WebViewProviderHandler page(int id) {
    WebViewProviderHandler found = null;
    WebViewProviderHandler shown = null;
    for (WebViewProviderHandler page : pages()) {
      if (id < 0 || page.id == id) found = page;
      if (id < 0 && page.shown()) shown = page;
    }
    if (shown != null) found = shown;
    if (found == null) {
      throw new IllegalArgumentException(id < 0 ? "no WebView is open" : "no WebView " + id);
    }
    return found;
  }

  /** The user agent of a device's WebView of the engine's Chrome version. */
  public static String defaultUserAgent() {
    Chromium engine = chromium();
    String version = engine == null ? "120.0.0.0" : Chromium.chromeVersion(engine.version);
    return String.format(
        Locale.ROOT,
        "Mozilla/5.0 (Linux; Android %s; %s Build/%s; wv) AppleWebKit/537.36 (KHTML, like Gecko)"
            + " Version/4.0 Chrome/%s Mobile Safari/537.36",
        Build.VERSION.RELEASE,
        Build.MODEL,
        Build.ID,
        version);
  }

  /** {@code com.google.android.webview}, at the engine's version, for getCurrentWebViewPackage. */
  public static synchronized PackageInfo currentPackage() {
    if (packageInfo != null) return packageInfo;
    Chromium engine = chromium();
    String version = engine == null ? "120.0.0.0" : Chromium.chromeVersion(engine.version);
    PackageInfo info = new PackageInfo();
    info.packageName = WEBVIEW_PACKAGE;
    info.versionName = version;
    long code;
    try {
      String[] parts = version.split("\\.");
      code = Long.parseLong(parts[0]) * 100_000L + (parts.length > 2 ? Long.parseLong(parts[2]) : 0);
    } catch (RuntimeException e) {
      code = 1;
    }
    info.setLongVersionCode(code * 10);
    ApplicationInfo application = new ApplicationInfo();
    application.packageName = WEBVIEW_PACKAGE;
    application.enabled = true;
    application.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
    info.applicationInfo = application;
    packageInfo = info;
    return info;
  }

  /** The cookie manager every WebView of the app shares. */
  public static android.webkit.CookieManager cookieManager() {
    return SimulatorCookieManager.get();
  }

  /**
   * Gives the framework's {@code WebViewFactory} the simulator's provider factory and package, so
   * the framework's static WebView calls ({@code WebView.setWebContentsDebuggingEnabled}, {@code
   * WebSettings.getDefaultUserAgent}, …) find them instead of loading a WebView APK.
   */
  public static synchronized void installFactory() {
    if (factory != null) return;
    try {
      Class<?> factoryType = Class.forName("android.webkit.WebViewFactoryProvider");
      Class<?> staticsType = Class.forName("android.webkit.WebViewFactoryProvider$Statics");
      ClassLoader loader = factoryType.getClassLoader();
      Object statics =
          Proxy.newProxyInstance(loader, new Class<?>[] {staticsType}, WebViews::staticsCall);
      // The support library glue androidx.webkit loads from the WebView's class loader: the
      // settings features the framework's own WebSettings carry (WebViewSupportGlue).
      ClassLoader webViewClassLoader =
          new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
              if (name.equals(SupportLibReflectionUtil.class.getName())) {
                return SupportLibReflectionUtil.class;
              }
              throw new ClassNotFoundException(name);
            }
          };
      InvocationHandler handler =
          (proxy, method, args) ->
              switch (method.getName()) {
                case "getStatics" -> statics;
                case "getCookieManager" -> SimulatorCookieManager.get();
                case "getWebViewClassLoader" -> webViewClassLoader;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "SimulatorWebViewFactory";
                default -> defaultOf(method);
              };
      Object made = Proxy.newProxyInstance(loader, new Class<?>[] {factoryType}, handler);
      Class<?> webViewFactory = Class.forName("android.webkit.WebViewFactory");
      setStatic(webViewFactory, "sProviderInstance", made);
      // The package (getCurrentWebViewPackage) is the shadow's, read when asked: its version is
      // the engine's, and naming it must not start Chromium for an app that shows no page.
      factory = made;
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("webview: cannot install the WebView factory: " + e);
    }
  }

  private static void setStatic(Class<?> type, String name, Object value)
      throws ReflectiveOperationException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    field.set(null, value);
  }

  @SuppressWarnings("unchecked")
  private static Object staticsCall(Object proxy, Method method, Object[] args) {
    switch (method.getName()) {
      case "getDefaultUserAgent":
        return defaultUserAgent();
      case "clearClientCertPreferences":
        if (args != null && args[0] instanceof Runnable done) {
          new Handler(Looper.getMainLooper()).post(done);
        }
        return null;
      case "initSafeBrowsing":
        // No Safe Browsing here.
        if (args != null && args.length > 1 && args[1] instanceof ValueCallback<?> callback) {
          new Handler(Looper.getMainLooper())
              .post(() -> ((ValueCallback<Boolean>) callback).onReceiveValue(false));
        }
        return null;
      case "setSafeBrowsingWhitelist":
      case "setSafeBrowsingAllowlist":
        if (args != null && args.length > 1 && args[1] instanceof ValueCallback<?> callback) {
          new Handler(Looper.getMainLooper())
              .post(() -> ((ValueCallback<Boolean>) callback).onReceiveValue(true));
        }
        return null;
      case "getSafeBrowsingPrivacyPolicyUrl":
        return Uri.parse("https://policies.google.com/privacy");
      case "getVariationsHeader":
        return "";
      case "hashCode":
        return System.identityHashCode(proxy);
      case "equals":
        return proxy == args[0];
      case "toString":
        return "SimulatorWebViewStatics";
      default:
        return defaultOf(method);
    }
  }

  private static Object defaultOf(Method method) {
    Class<?> type = method.getReturnType();
    if (type == boolean.class) return false;
    if (type == int.class) return 0;
    if (type == long.class) return 0L;
    if (type == float.class) return 0f;
    if (type == double.class) return 0d;
    if (type.isInterface()) return ReflectionHelpers.createDeepProxy(type);
    return null;
  }

  static JSONObject put(JSONObject json, String key, Object value) {
    try {
      return json.put(key, value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
