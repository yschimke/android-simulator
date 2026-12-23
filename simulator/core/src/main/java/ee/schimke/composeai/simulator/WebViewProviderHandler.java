package ee.schimke.composeai.simulator;

import ee.schimke.composeai.chromium.Cdp;
import ee.schimke.composeai.chromium.Chromium;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.SimulatorWebResourceError;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One {@link WebView}'s engine, as the framework sees one: the view's {@code WebViewProvider} and
 * its {@code ViewDelegate} and {@code ScrollDelegate} (hidden interfaces, implemented as proxies of
 * this handler), so the real {@code WebView} class runs and every call reaches here as a device's
 * Chromium provider gets it. The page is a {@link WebViewTab} of the host Chromium.
 *
 * <p>Calls that drive the page run in order on the view's engine thread, so the main thread never
 * waits on Chromium except where an answer is due at once (the accessibility nodes, and a picture
 * after a touch). The page's events come back on the connection's events thread and are posted to the
 * main thread, where the app's {@link WebViewClient} and {@link WebChromeClient} hear them as on a
 * device; {@code shouldInterceptRequest} and {@code @JavascriptInterface} methods run on threads of
 * their own, as there.
 */
final class WebViewProviderHandler implements InvocationHandler, WebViewTab.Client {

  private static final String TAG = "WebView";

  /** How long the main thread waits for a picture of the page after a touch or key. */
  private static final long REFRESH_TIMEOUT_MS = 600;

  final int id;
  final WebView view;
  final Object provider;
  private final Object viewDelegate;
  private final Object scrollDelegate;
  private final Object privateAccess;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService engine;
  private final ExecutorService bridgeThread;
  private final ExecutorService io;
  private final float density;
  private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final AtomicReference<byte[]> nextFrame = new AtomicReference<>();
  private final AtomicBoolean framePosted = new AtomicBoolean();
  private final Map<String, Bridged> interfaces = new java.util.concurrent.ConcurrentHashMap<>();
  private final SimulatorWebSettings settings;
  private final PageNodes nodes;
  private volatile WebViewTab tab;
  /** The page, for {@link #CLEANER}: closed when the app drops its WebView without destroy(). */
  private final java.util.concurrent.atomic.AtomicReference<WebViewTab> page =
      new java.util.concurrent.atomic.AtomicReference<>();

  private boolean detached = true;
  private Future<?> opening;
  private volatile WebViewClient client;
  private volatile WebChromeClient chrome;
  private android.webkit.DownloadListener downloads;
  private Bitmap frame;
  private volatile String url;
  private volatile String originalUrl;
  /** Each history entry's original URL, by its id: a revisit makes no new request. */
  private final Map<Integer, String> entryOriginals = new HashMap<>();

  /**
   * The current history entry's original URL: an entry seen before (back or forward, from the
   * back-forward cache, within the document or not, a reload) has the one its first visit had; a
   * new entry has [newEntry] (a same-document navigation's own URL), else the one its commit gave.
   * While a load the app started has not committed, its own original URL stands. Main thread.
   */
  private void rememberOriginal(JSONObject read, String newEntry) {
    if (loadPending) return;
    JSONArray entries = read.optJSONArray("entries");
    JSONObject current = entries == null ? null : entries.optJSONObject(read.optInt("currentIndex"));
    if (current == null || !current.has("id")) return;
    int entry = current.optInt("id");
    String known = entryOriginals.get(entry);
    if (known != null) {
      originalUrl = known;
      return;
    }
    if (newEntry != null) originalUrl = newEntry;
    if (originalUrl != null) {
      if (entryOriginals.size() > 200) entryOriginals.clear();
      entryOriginals.put(entry, originalUrl);
    }
  }

  /** A load the app started (loadUrl and the like) that has not committed or failed yet. */
  private boolean loadPending;

  /** loadDataWithBaseURL's {base URL, history URL}, until that load commits. */
  private String[] historyUrl;
  private volatile String title = "";
  private volatile int progress = 100;
  private volatile boolean canGoBack;
  private volatile boolean canGoForward;
  private volatile JSONObject history = new JSONObject();
  private volatile double contentWidth;
  private volatile double contentHeight;
  private volatile double scrollX;
  private volatile double scrollY;
  private volatile boolean painting;
  private boolean paused;
  private boolean destroyed;
  private boolean reloading;
  private PageScroll scroll;

  /** How far the page has still to be moved, across and down; guarded by itself. */
  private final double[] unsent = new double[2];

  /** An object of {@code addJavascriptInterface}, and its script's identifier once added. */
  private static final class Bridged {
    final Object object;
    volatile String script;

    Bridged(Object object) {
      this.object = object;
    }
  }

  /** Closes the pages of WebViews the app let go of without {@code destroy()}. */
  private static final java.lang.ref.Cleaner CLEANER = java.lang.ref.Cleaner.create();

  WebViewProviderHandler(WebView view, int id) {
    this.view = view;
    this.id = id;
    this.density = view.getResources().getDisplayMetrics().density;
    this.engine = Executors.newSingleThreadExecutor(thread("webview-" + id));
    this.bridgeThread = Executors.newSingleThreadExecutor(thread("JavaBridge-" + id));
    this.io = Executors.newFixedThreadPool(2, thread("webview-io-" + id));
    this.settings = new SimulatorWebSettings(this);
    this.nodes = new PageNodes(view, this::elements, "android.webkit.WebView");
    // A WebView the app drops is collected, as on a device; its page goes with it. Nothing on the
    // engine's side holds this handler but weakly (WeakClient).
    java.util.concurrent.atomic.AtomicReference<WebViewTab> held = page;
    ExecutorService[] threads = {engine, bridgeThread, io};
    int number = id;
    CLEANER.register(
        this,
        () -> {
          WebViewTab gone = held.get();
          if (gone != null && !gone.isClosed()) {
            gone.close();
            WebViews.collected(number);
          }
          for (ExecutorService thread : threads) thread.shutdown();
        });
    try {
      Class<?> providerType = Class.forName("android.webkit.WebViewProvider");
      Class<?> viewType = Class.forName("android.webkit.WebViewProvider$ViewDelegate");
      Class<?> scrollType = Class.forName("android.webkit.WebViewProvider$ScrollDelegate");
      ClassLoader loader = providerType.getClassLoader();
      provider = Proxy.newProxyInstance(loader, new Class<?>[] {providerType}, this);
      viewDelegate = Proxy.newProxyInstance(loader, new Class<?>[] {viewType}, this);
      scrollDelegate = Proxy.newProxyInstance(loader, new Class<?>[] {scrollType}, this);
      privateAccess =
          Class.forName("android.webkit.WebView$PrivateAccess")
              .getConstructor(WebView.class)
              .newInstance(view);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("this framework has no WebViewProvider", e);
    }
  }

  private static java.util.concurrent.ThreadFactory thread(String name) {
    return r -> {
      Thread thread = new Thread(r, name);
      thread.setDaemon(true);
      return thread;
    };
  }

  // -------------------------------------------------------------------------------------------
  // The provider's calls, on the main thread

  @Override
  public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
    String name = method.getName();
    Object[] a = args == null ? new Object[0] : args;
    if (method.getDeclaringClass() == Object.class) {
      return switch (name) {
        case "hashCode" -> System.identityHashCode(proxy);
        case "equals" -> proxy == a[0];
        default -> "WebViewProvider(" + id + ", " + url + ")";
      };
    }
    if (proxy == viewDelegate) return viewCall(proxy, method, name, a);
    if (proxy == scrollDelegate) return scrollCall(name);
    return providerCall(proxy, method, name, a);
  }

  @SuppressWarnings("unchecked")
  private Object providerCall(Object proxy, Method method, String name, Object[] a)
      throws Throwable {
    switch (name) {
      case "init" -> init((Map<String, Object>) a[0]);
      case "getViewDelegate" -> {
        return viewDelegate;
      }
      case "getScrollDelegate" -> {
        return scrollDelegate;
      }
      case "loadUrl" -> loadUrl((String) a[0], a.length > 1 ? (Map<String, String>) a[1] : null);
      case "postUrl" -> post((String) a[0], (byte[]) a[1]);
      case "loadData" -> loadData((String) a[0], (String) a[1], (String) a[2]);
      case "loadDataWithBaseURL" ->
          loadDataWithBaseUrl(
              (String) a[0], (String) a[1], (String) a[2], (String) a[3], (String) a[4]);
      case "evaluateJavaScript" -> evaluate((String) a[0], (ValueCallback<String>) a[1]);
      case "stopLoading" -> {
        // A stopped load neither commits nor fails: the current entry's original stands again.
        loadPending = false;
        run(WebViewTab::stop);
      }
      case "reload" -> {
        reloading = true;
        run(WebViewTab::reload);
      }
      case "canGoBack" -> {
        return canGoBack;
      }
      case "canGoForward" -> {
        return canGoForward;
      }
      case "canGoBackOrForward" -> {
        return canGo((Integer) a[0]);
      }
      case "goBack" -> go(-1);
      case "goForward" -> go(1);
      case "goBackOrForward" -> go((Integer) a[0]);
      case "clearHistory" ->
          run(
              t -> {
                t.clearHistory();
                // No navigation follows: read the history again, which now holds only the
                // current entry, so canGoBack and canGoForward say so.
                afterHistory(() -> {});
              });
      case "copyBackForwardList" -> {
        return backForwardList();
      }
      case "getUrl" -> {
        return url;
      }
      case "getOriginalUrl" -> {
        return originalUrl;
      }
      case "getTitle" -> {
        return title;
      }
      case "getProgress" -> {
        return progress;
      }
      case "getContentHeight" -> {
        return (int) Math.round(contentHeight);
      }
      case "getContentWidth" -> {
        return (int) Math.round(contentWidth);
      }
      case "getScale" -> {
        return density;
      }
      case "setWebViewClient" -> setClient((WebViewClient) a[0]);
      case "getWebViewClient" -> {
        WebViewClient now = client;
        return now != null ? now : new WebViewClient();
      }
      case "setWebChromeClient" -> chrome = (WebChromeClient) a[0];
      case "getWebChromeClient" -> {
        return chrome;
      }
      case "setDownloadListener" -> downloads = (android.webkit.DownloadListener) a[0];
      case "getSettings" -> {
        return settings;
      }
      case "addJavascriptInterface" -> addInterface(a[0], (String) a[1]);
      case "removeJavascriptInterface" -> removeInterface((String) a[0]);
      case "destroy" -> destroy();
      case "onPause" -> paused = true;
      case "onResume" -> paused = false;
      case "isPaused" -> {
        return paused;
      }
      case "getHitTestResult" -> {
        return Class.forName("android.webkit.WebView$HitTestResult")
            .getConstructor()
            .newInstance();
      }
      case "insertVisualStateCallback" -> visualState((Long) a[0], (WebView.VisualStateCallback) a[1]);
      case "pageUp", "pageDown" -> {
        boolean up = name.equals("pageUp");
        boolean edge = (Boolean) a[0];
        String script =
            up
                ? (edge ? "scrollTo(0, 0)" : "scrollBy(0, -innerHeight * 0.9)")
                : (edge
                    ? "scrollTo(0, document.documentElement.scrollHeight)"
                    : "scrollBy(0, innerHeight * 0.9)");
        run(t -> t.evaluate(script));
        return true;
      }
      default -> {
        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, a);
      }
    }
    return defaultValue(method.getReturnType());
  }

  private Object viewCall(Object proxy, Method method, String name, Object[] a) throws Throwable {
    switch (name) {
      case "onDraw" -> draw((Canvas) a[0]);
      case "onSizeChanged" -> sized((Integer) a[0], (Integer) a[1]);
      case "onAttachedToWindow" -> {
        detached = false;
        updatePainting();
        updateColorScheme();
      }
      case "onConfigurationChanged" -> updateColorScheme();
      case "onDetachedFromWindow" -> {
        // Still attached while it hears it.
        detached = true;
        updatePainting();
      }
      case "onWindowVisibilityChanged" -> updatePainting();
      case "onVisibilityChanged" -> updatePainting();
      case "onMeasure" -> measure((Integer) a[0], (Integer) a[1]);
      case "onTouchEvent" -> {
        return touch((MotionEvent) a[0]);
      }
      case "onKeyDown" -> {
        return keyDown((Integer) a[0], (KeyEvent) a[1]);
      }
      case "onKeyUp" -> {
        int keyCode = (Integer) a[0];
        return keyCode != KeyEvent.KEYCODE_BACK && tab != null && handlesKey(keyCode);
      }
      case "onKeyMultiple" -> {
        return false;
      }
      case "dispatchKeyEvent" -> {
        return access("super_dispatchKeyEvent", new Class<?>[] {KeyEvent.class}, a[0]);
      }
      case "requestFocus" -> {
        return access(
            "super_requestFocus", new Class<?>[] {int.class, Rect.class}, a[0], a[1]);
      }
      case "setFrame" -> {
        return access(
            "super_setFrame",
            new Class<?>[] {int.class, int.class, int.class, int.class},
            a[0],
            a[1],
            a[2],
            a[3]);
      }
      case "performAccessibilityAction" -> {
        return access(
            "super_performAccessibilityAction",
            new Class<?>[] {int.class, android.os.Bundle.class},
            a[0],
            a[1]);
      }
      case "performLongClick" -> {
        return access("super_performLongClick", new Class<?>[0]);
      }
      case "onGenericMotionEvent" -> {
        if (opening != null && scroll().wheel((MotionEvent) a[0])) return true;
        return access("super_onGenericMotionEvent", new Class<?>[] {MotionEvent.class}, a[0]);
      }
      case "onHoverEvent" -> {
        return access("super_onHoverEvent", new Class<?>[] {MotionEvent.class}, a[0]);
      }
      case "setLayoutParams" ->
          access(
              "super_setLayoutParams",
              new Class<?>[] {android.view.ViewGroup.LayoutParams.class},
              a[0]);
      case "onCreateInputConnection" -> {
        return inputConnection((EditorInfo) a[0]);
      }
      case "onCheckIsTextEditor" -> {
        return true;
      }
      case "getAccessibilityNodeProvider" -> {
        return tab == null ? null : nodes;
      }
      case "onInitializeAccessibilityNodeInfo" ->
          ((android.view.accessibility.AccessibilityNodeInfo) a[0])
              .setClassName("android.webkit.WebView");
      case "setBackgroundColor" -> {
        int color = (Integer) a[0];
        run(t -> t.background(color));
      }
      case "getHandler" -> {
        return a[0];
      }
      case "findFocus" -> {
        return a[0];
      }
      case "shouldDelayChildPressedState", "requestChildRectangleOnScreen", "onDragEvent",
          "onTrackballEvent" -> {
        return false;
      }
      case "onApplyWindowInsets", "onResolvePointerIcon" -> {
        return null;
      }
      default -> {
        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, a);
      }
    }
    return defaultValue(method.getReturnType());
  }

  private Object scrollCall(String name) {
    return switch (name) {
      case "computeVerticalScrollRange" ->
          (int) Math.max(view.getHeight(), Math.round(contentHeight * density));
      case "computeVerticalScrollOffset" -> (int) Math.round(scrollY * density);
      case "computeVerticalScrollExtent" -> view.getHeight();
      case "computeHorizontalScrollRange" ->
          (int) Math.max(view.getWidth(), Math.round(contentWidth * density));
      case "computeHorizontalScrollOffset" -> (int) Math.round(scrollX * density);
      default -> null;
    };
  }

  private boolean access(String name, Class<?>[] types, Object... args) {
    try {
      Object result = privateAccess.getClass().getMethod(name, types).invoke(privateAccess, args);
      return result instanceof Boolean b && b;
    } catch (ReflectiveOperationException e) {
      return false;
    }
  }

  private static Object defaultValue(Class<?> type) {
    if (type == boolean.class) return false;
    if (type == int.class) return 0;
    if (type == long.class) return 0L;
    if (type == float.class) return 0f;
    if (type == double.class) return 0d;
    if (type == short.class) return (short) 0;
    if (type == byte.class) return (byte) 0;
    if (type == char.class) return (char) 0;
    return null;
  }

  // -------------------------------------------------------------------------------------------
  // The page

  private void init(Map<String, Object> javaScriptInterfaces) {
    boolean dark = darkTheme();
    colorSchemeDark = dark;
    view.setWillNotDraw(false);
    view.setFocusable(true);
    view.setFocusableInTouchMode(true);
    view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    Chromium chromium = WebViews.chromium();
    if (chromium != null) {
      android.util.DisplayMetrics metrics = view.getResources().getDisplayMetrics();
      int cssWidth = Math.max(1, Math.round(metrics.widthPixels / density));
      int cssHeight = Math.max(1, Math.round(metrics.heightPixels / density));
      String userAgent = settings.getUserAgentString();
      opening =
          engine.submit(
              () -> {
                try {
                  WebViewTab.context(chromium);
                  SimulatorCookieManager.get().started(chromium);
                  WebViewTab opened =
                      WebViewTab.open(
                          chromium, new WeakClient(this), cssWidth, cssHeight, density, userAgent);
                  // The settings as they are now, before any load the app has queued: JavaScript
                  // is off until the app turns it on, as on a device. A change after this is
                  // queued behind it.
                  opened.scriptsEnabled(settings.getJavaScriptEnabled());
                  opened.wideViewPort(settings.getUseWideViewPort());
                  opened.acceptCookies(SimulatorCookieManager.get().acceptCookie());
                  if (settings.getBlockNetworkLoads()) opened.networkBlocked(true);
                  opened.colorScheme(dark);
                  page.set(opened);
                  tab = opened;
                } catch (RuntimeException e) {
                  System.err.println("webview: cannot open a page: " + e);
                  main.post(
                      () -> {
                        JSONObject body = describe();
                        put(body, "error", String.valueOf(e));
                        WebViews.event("error", body);
                      });
                }
              });
    }
    WebViews.opened(this);
    if (javaScriptInterfaces != null) {
      for (Map.Entry<String, Object> entry : javaScriptInterfaces.entrySet()) {
        addInterface(entry.getValue(), entry.getKey());
      }
    }
  }

  /** The {@code prefers-color-scheme} last given the page: dark or not. */
  private boolean colorSchemeDark;

  /** The page's {@code prefers-color-scheme} follows the view's theme again, if it changed. */
  private void updateColorScheme() {
    boolean dark = darkTheme();
    if (dark == colorSchemeDark) return;
    colorSchemeDark = dark;
    run(t -> t.colorScheme(dark));
  }

  /**
   * Whether the page should see {@code prefers-color-scheme: dark}: as a device's WebView does for
   * an app targeting Android 13 or later, by the theme's {@code isLightTheme} (a DayNight theme
   * sets it per mode), or by the configuration's night mode where the theme does not say. Earlier
   * apps get a light page, as without force dark.
   */
  private boolean darkTheme() {
    android.content.Context context = view.getContext();
    if (context.getApplicationInfo().targetSdkVersion < 33) return false;
    android.util.TypedValue value = new android.util.TypedValue();
    if (context.getTheme().resolveAttribute(android.R.attr.isLightTheme, value, true)
        && value.type == android.util.TypedValue.TYPE_INT_BOOLEAN) {
      return value.data == 0;
    }
    return (context.getResources().getConfiguration().uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
        == android.content.res.Configuration.UI_MODE_NIGHT_YES;
  }

  /** Runs [op] on the page, in order, once it is open; nothing without one. */
  private void run(Consumer<WebViewTab> op) {
    if (destroyed || opening == null) return;
    engine.execute(
        () -> {
          WebViewTab now = tab;
          if (now == null || now.isClosed()) return;
          try {
            op.accept(now);
          } catch (RuntimeException e) {
            System.err.println("webview " + id + ": " + e);
          }
        });
  }

  private void loadUrl(String target, Map<String, String> headers) {
    if (target == null) return;
    if (target.startsWith("javascript:")) {
      String script = Uri.decode(target.substring("javascript:".length()));
      run(t -> t.evaluate(script));
      return;
    }
    url = target;
    originalUrl = target;
    historyUrl = null;
    loadPending = true;
    Map<String, String> sent = headers == null ? Map.of() : new HashMap<>(headers);
    run(t -> t.navigate(target, new WebViewTab.Load(sent, null, null)));
  }

  private void post(String target, byte[] body) {
    url = target;
    originalUrl = target;
    historyUrl = null;
    loadPending = true;
    run(t -> t.navigate(target, new WebViewTab.Load(null, null, null, body)));
  }

  private void loadData(String data, String mimeType, String encoding) {
    String mime = mimeType == null || mimeType.isEmpty() ? "text/html" : mimeType;
    String target =
        "base64".equalsIgnoreCase(encoding)
            ? "data:" + mime + ";base64," + data
            : "data:" + mime + ";charset=utf-8;base64,"
                + Base64.getEncoder().encodeToString(utf8(data));
    url = target;
    originalUrl = target;
    historyUrl = null;
    loadPending = true;
    run(t -> t.navigate(target, new WebViewTab.Load(null, null, null)));
  }

  private void loadDataWithBaseUrl(
      String baseUrl, String data, String mimeType, String encoding, String historyUrl) {
    String mime = mimeType == null || mimeType.isEmpty() ? "text/html" : mimeType;
    boolean served =
        baseUrl != null
            && (baseUrl.startsWith("http://")
                || baseUrl.startsWith("https://")
                || baseUrl.startsWith("file:///android_"));
    if (!served) {
      loadData(
          "base64".equalsIgnoreCase(encoding)
              ? data
              : Base64.getEncoder().encodeToString(utf8(data == null ? "" : data)),
          mime,
          "base64");
      return;
    }
    byte[] body =
        "base64".equalsIgnoreCase(encoding)
            ? Base64.getDecoder().decode(data)
            : utf8(data == null ? "" : data);
    url = historyUrl != null && !historyUrl.isEmpty() ? historyUrl : baseUrl;
    originalUrl = url;
    loadPending = true;
    // The page loads at the base URL; the app named its history entry: that is its original URL.
    this.historyUrl = historyUrl != null && !historyUrl.isEmpty() ? new String[] {baseUrl, url} : null;
    String contentType = mime.contains("charset") ? mime : mime + "; charset=utf-8";
    run(t -> t.navigate(baseUrl, new WebViewTab.Load(null, body, contentType)));
  }

  private void evaluate(String script, ValueCallback<String> callback) {
    if (opening == null) {
      if (callback != null) main.post(() -> callback.onReceiveValue("null"));
      return;
    }
    run(
        t ->
            t.evaluate(script)
                .thenAccept(
                    json -> {
                      if (callback != null) main.post(() -> callback.onReceiveValue(json));
                    }));
  }

  private boolean canGo(int steps) {
    JSONArray entries = history.optJSONArray("entries");
    int index = history.optInt("currentIndex") + steps;
    return entries != null && index >= firstEntry(entries) && index < entries.length();
  }

  /** The first history entry that is the app's: every tab starts at {@code about:blank}. */
  private static int firstEntry(JSONArray entries) {
    JSONObject first = entries.optJSONObject(0);
    return first != null && "about:blank".equals(first.optString("url")) && entries.length() > 1
        ? 1
        : 0;
  }

  private void go(int steps) {
    if (!canGo(steps)) return;
    run(t -> t.go(steps));
  }

  private WebBackForwardList backForwardList() {
    JSONArray entries = history.optJSONArray("entries");
    List<WebHistoryItem> items = new ArrayList<>();
    int skip = entries == null ? 0 : firstEntry(entries);
    for (int i = skip; entries != null && i < entries.length(); i++) {
      JSONObject entry = entries.optJSONObject(i);
      items.add(new HistoryItem(entry.optString("url"), entry.optString("title")));
    }
    int current = Math.max(-1, history.optInt("currentIndex", -1) - skip);
    return new BackForwardList(items, Math.min(current, items.size() - 1));
  }

  private void setClient(WebViewClient now) {
    client = now;
    boolean intercepts = overrides(now, "shouldInterceptRequest", WebResourceRequest.class)
        || overrides(now, "shouldInterceptRequest", String.class);
    run(t -> t.interceptAll(intercepts));
  }

  private static boolean overrides(Object client, String method, Class<?> second) {
    if (client == null) return false;
    for (Class<?> type = client.getClass();
        type != null && type != WebViewClient.class;
        type = type.getSuperclass()) {
      try {
        type.getDeclaredMethod(method, WebView.class, second);
        return true;
      } catch (NoSuchMethodException e) {
        // Look further up.
      }
    }
    return false;
  }

  private void visualState(long requestId, WebView.VisualStateCallback callback) {
    run(t -> t.evaluate("1").thenAccept(v -> main.post(() -> callback.onComplete(requestId))));
  }

  private void destroy() {
    if (destroyed) return;
    destroyed = true;
    WebViews.closed(this);
    engine.execute(
        () -> {
          WebViewTab now = tab;
          if (now != null) now.close();
        });
    engine.shutdown();
    bridgeThread.shutdown();
    io.shutdown();
    WebViews.event("closed", describe());
  }

  // -------------------------------------------------------------------------------------------
  // The Java bridge

  private void addInterface(Object object, String name) {
    if (object == null || name == null) return;
    removeInterface(name);
    Bridged bridged = new Bridged(object);
    interfaces.put(name, bridged);
    String script = bridgeScript(name, object.getClass());
    run(t -> bridged.script = t.addScript(script));
  }

  private void removeInterface(String name) {
    Bridged gone = interfaces.remove(name);
    if (gone == null) return;
    run(
        t -> {
          if (gone.script != null) t.removeScript(gone.script);
        });
  }

  /**
   * The script that puts [name] on {@code window} in every document from the next on: each of its
   * {@code @JavascriptInterface} methods returning nothing calls the bridge's binding; one returning
   * a value makes a synchronous request the engine answers ({@link WebViewTab#BRIDGE_PATH}).
   */
  static String bridgeScript(String name, Class<?> type) {
    List<String> voids = new ArrayList<>();
    List<String> values = new ArrayList<>();
    for (Method method : type.getMethods()) {
      if (!method.isAnnotationPresent(JavascriptInterface.class)) continue;
      if (Modifier.isStatic(method.getModifiers())) continue;
      List<String> list = method.getReturnType() == void.class ? voids : values;
      if (!list.contains(method.getName()) && !values.contains(method.getName())) {
        list.add(method.getName());
        if (list == values) voids.remove(method.getName());
      }
    }
    return "(() => {\n"
        + "  const name = "
        + JSONObject.quote(name)
        + ", post = globalThis."
        + WebViewTab.BRIDGE_BINDING
        + ";\n"
        + "  const message = (m, args) => JSON.stringify({o: name, m, a: Array.from(args), t: window === window.top ? document.title : ''});\n"
        + "  const object = {};\n"
        + "  for (const m of "
        + new JSONArray(voids)
        + ") object[m] = function() { post(message(m, arguments)); };\n"
        + "  for (const m of "
        + new JSONArray(values)
        + ") object[m] = function() {\n"
        + "    const x = new XMLHttpRequest();\n"
        + "    x.open('POST', (/^https?:$/.test(location.protocol) ? '' : "
        + JSONObject.quote(WebViewTab.BRIDGE_ORIGIN)
        + ") + "
        + JSONObject.quote(WebViewTab.BRIDGE_PATH)
        + ", false);\n"
        + "    x.send(message(m, arguments));\n"
        + "    const r = JSON.parse(x.responseText);\n"
        + "    if (r.error) throw new Error(r.error);\n"
        + "    return r.value;\n"
        + "  };\n"
        + "  Object.defineProperty(globalThis, name, {value: object, writable: true, configurable:"
        + " true});\n"
        + "})();";
  }

  /** Calls the method a bridge message names; its value, JSON-ready. */
  private Object callBridge(String payload) throws Exception {
    JSONObject message = new JSONObject(payload);
    Bridged bridged = interfaces.get(message.optString("o"));
    if (bridged == null) throw new IllegalStateException("no interface " + message.optString("o"));
    String name = message.optString("m");
    JSONArray args = message.optJSONArray("a");
    // Which method the page called, never its arguments (a token, a message of the app's).
    String object = message.optString("o");
    main.post(
        () -> {
          JSONObject body = describe();
          put(body, "interface", object);
          put(body, "method", name);
          WebViews.event("bridge", body);
        });
    int count = args == null ? 0 : args.length();
    for (Method method : bridged.object.getClass().getMethods()) {
      if (!method.getName().equals(name) || method.getParameterCount() != count) continue;
      if (!method.isAnnotationPresent(JavascriptInterface.class)) continue;
      Class<?>[] types = method.getParameterTypes();
      Object[] values = new Object[count];
      for (int i = 0; i < count; i++) values[i] = convert(args.opt(i), types[i]);
      method.setAccessible(true);
      try {
        return jsonValue(method.invoke(bridged.object, values));
      } catch (java.lang.reflect.InvocationTargetException e) {
        throw e.getCause() instanceof Exception cause ? cause : e;
      }
    }
    throw new NoSuchMethodException("Method not found");
  }

  /** A JavaScript argument as the Java parameter [type] takes it, as WebView converts one. */
  static Object convert(Object value, Class<?> type) {
    boolean missing = value == null || value == JSONObject.NULL;
    if (type == String.class) {
      if (missing) return null;
      if (value instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) {
        return Long.toString(n.longValue());
      }
      return String.valueOf(value);
    }
    double number = value instanceof Number n ? n.doubleValue() : 0;
    if (type == int.class || type == Integer.class) return (int) number;
    if (type == long.class || type == Long.class) return (long) number;
    if (type == double.class || type == Double.class) return number;
    if (type == float.class || type == Float.class) return (float) number;
    if (type == short.class || type == Short.class) return (short) number;
    if (type == byte.class || type == Byte.class) return (byte) number;
    if (type == char.class || type == Character.class) return (char) number;
    if (type == boolean.class || type == Boolean.class) return value instanceof Boolean b && b;
    return null;
  }

  private static Object jsonValue(Object value) {
    if (value == null) return JSONObject.NULL;
    if (value instanceof String || value instanceof Number || value instanceof Boolean) {
      return value;
    }
    if (value instanceof Character c) return String.valueOf(c);
    return JSONObject.NULL;
  }

  // -------------------------------------------------------------------------------------------
  // The view

  private void sized(int width, int height) {
    if (width <= 0 || height <= 0) return;
    int cssWidth = Math.max(1, Math.round(width / density));
    int cssHeight = Math.max(1, Math.round(height / density));
    run(t -> t.resize(cssWidth, cssHeight, density));
    updatePainting();
  }

  private void measure(int widthSpec, int heightSpec) {
    int width = View.MeasureSpec.getSize(widthSpec);
    int height = View.MeasureSpec.getSize(heightSpec);
    int widthMode = View.MeasureSpec.getMode(widthSpec);
    int heightMode = View.MeasureSpec.getMode(heightSpec);
    if (widthMode == View.MeasureSpec.EXACTLY && heightMode == View.MeasureSpec.EXACTLY) return;
    android.util.DisplayMetrics metrics = view.getResources().getDisplayMetrics();
    int measuredWidth =
        widthMode == View.MeasureSpec.UNSPECIFIED
            ? (contentWidth > 0 ? (int) Math.round(contentWidth * density) : metrics.widthPixels)
            : width;
    int content = contentHeight > 0 ? (int) Math.round(contentHeight * density) : 0;
    int measuredHeight =
        switch (heightMode) {
          case View.MeasureSpec.EXACTLY -> height;
          case View.MeasureSpec.AT_MOST -> content > 0 ? Math.min(content, height) : height;
          default -> content > 0 ? content : metrics.heightPixels;
        };
    try {
      privateAccess
          .getClass()
          .getMethod("setMeasuredDimension", int.class, int.class)
          .invoke(privateAccess, measuredWidth, measuredHeight);
    } catch (ReflectiveOperationException e) {
      // AbsoluteLayout's measure stands.
    }
  }

  /** Frames come while the view is on screen: attached, shown and its window visible. */
  private void updatePainting() {
    boolean on =
        !destroyed
            && !detached
            && view.isAttachedToWindow()
            && view.isShown()
            && view.getWindowVisibility() == View.VISIBLE
            && view.getWidth() > 0
            && view.getHeight() > 0;
    if (on == painting) return;
    painting = on;
    run(t -> t.paint(on));
  }

  private void draw(Canvas canvas) {
    Bitmap shown = frame;
    if (shown == null) return;
    int left = view.getScrollX();
    int top = view.getScrollY();
    canvas.drawBitmap(
        shown,
        new Rect(0, 0, shown.getWidth(), shown.getHeight()),
        new Rect(left, top, left + view.getWidth(), top + view.getHeight()),
        paint);
  }

  private void showFrame(byte[] bytes) {
    Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
    if (bitmap == null) return;
    frame = bitmap;
    view.invalidate();
  }

  /** After input, the page as it is now: a screenshot right after a tap shows what it did. */
  private void refresh() {
    if (!painting || destroyed || opening == null) return;
    Future<byte[]> picture =
        engine.submit(
            () -> {
              WebViewTab now = tab;
              return now == null ? null : now.capture(REFRESH_TIMEOUT_MS);
            });
    try {
      byte[] bytes = picture.get(REFRESH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      if (bytes != null) showFrame(bytes);
    } catch (Exception e) {
      // The screencast's next frame will do.
    }
  }

  private boolean touch(MotionEvent event) {
    if (opening == null) return false;
    int action = event.getActionMasked();
    boolean scrolling = scroll().touch(event);
    if (action == MotionEvent.ACTION_UP) {
      if (!scrolling) {
        // On a tap, not on the down: focus shows the keyboard, which a scroll does not ask for.
        if (!view.hasFocus()) view.requestFocus();
        double x = event.getX() / density;
        double y = event.getY() / density;
        run(t -> t.tap(x, y));
      } else {
        run(this::refreshMetrics);
      }
      refresh();
    }
    return true;
  }

  private PageScroll scroll() {
    if (scroll == null) {
      scroll = new PageScroll(view, ViewConfiguration.get(view.getContext()), this::scrollPage);
    }
    return scroll;
  }

  /** Moves the page; movements that come while one is on its way to the browser go as one. */
  private void scrollPage(double x, double y, double dx, double dy) {
    if (destroyed || opening == null) return;
    synchronized (unsent) {
      boolean waiting = unsent[0] != 0 || unsent[1] != 0;
      unsent[0] += dx;
      unsent[1] += dy;
      if (waiting) return;
    }
    engine.execute(
        () -> {
          double byX;
          double byY;
          synchronized (unsent) {
            byX = unsent[0];
            byY = unsent[1];
            unsent[0] = unsent[1] = 0;
          }
          WebViewTab now = tab;
          if (now == null || now.isClosed() || (byX == 0 && byY == 0)) return;
          try {
            now.wheel(x, y, byX, byY);
          } catch (RuntimeException e) {
            System.err.println("webview " + id + ": " + e);
          }
        });
  }

  private boolean handlesKey(int keyCode) {
    return keyCode != KeyEvent.KEYCODE_BACK
        && keyCode != KeyEvent.KEYCODE_VOLUME_UP
        && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN
        && keyCode != KeyEvent.KEYCODE_HOME;
  }

  private boolean keyDown(int keyCode, KeyEvent event) {
    if (opening == null || !handlesKey(keyCode)) return false;
    int modifiers =
        ChromiumTab.modifiers(
            event.isAltPressed(), event.isCtrlPressed(), event.isMetaPressed(), event.isShiftPressed());
    BrowserKeys.Key key = BrowserKeys.of(keyCode);
    boolean shortcut = event.isCtrlPressed() || event.isMetaPressed();
    String command = shortcut ? BrowserKeys.command(keyCode) : null;
    if (command != null) {
      String letter = BrowserKeys.letter(keyCode);
      int windows = BrowserKeys.windowsLetter(keyCode);
      run(t -> t.command(command, letter, windows, modifiers));
    } else if (key != null) {
      run(t -> t.key(key.key, key.code, key.windowsCode, modifiers));
    } else {
      int unicode = event.getUnicodeChar(event.getMetaState());
      if (unicode == 0 || shortcut) return false;
      String text = new String(Character.toChars(unicode));
      run(t -> t.insertText(text));
    }
    refresh();
    return true;
  }

  private InputConnection inputConnection(EditorInfo info) {
    info.inputType = EditorInfo.TYPE_CLASS_TEXT;
    info.imeOptions = EditorInfo.IME_ACTION_GO;
    return new BaseInputConnection(view, false) {
      @Override
      public boolean commitText(CharSequence text, int newCursorPosition) {
        String typed = text.toString();
        run(t -> t.insertText(typed));
        return true;
      }

      @Override
      public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        run(
            t -> {
              for (int i = 0; i < beforeLength; i++) t.key("Backspace", "Backspace", 8, 0);
            });
        return true;
      }
    };
  }

  /** The page's elements in view, for {@link PageNodes}: read now, on the main thread. */
  private JSONArray elements() {
    WebViewTab now = tab;
    if (now == null || destroyed) return new JSONArray();
    Future<JSONArray> read = engine.submit(now::elements);
    try {
      return read.get(Cdp.TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      return new JSONArray();
    }
  }

  private void refreshMetrics(WebViewTab t) {
    JSONObject metrics = t.layoutMetrics();
    JSONObject size = metrics.optJSONObject("cssContentSize");
    if (size != null) {
      contentWidth = size.optDouble("width");
      contentHeight = size.optDouble("height");
    }
    JSONObject viewport = metrics.optJSONObject("cssVisualViewport");
    if (viewport != null) {
      scrollX = viewport.optDouble("pageX");
      scrollY = viewport.optDouble("pageY");
    }
  }

  // -------------------------------------------------------------------------------------------
  // The page's events, on the connection's events thread

  @Override
  public void frame(byte[] jpeg, JSONObject metadata) {
    scrollX = metadata.optDouble("scrollOffsetX", scrollX);
    scrollY = metadata.optDouble("scrollOffsetY", scrollY);
    nextFrame.set(jpeg);
    if (framePosted.compareAndSet(false, true)) {
      main.post(
          () -> {
            framePosted.set(false);
            byte[] bytes = nextFrame.getAndSet(null);
            if (bytes != null && !destroyed) showFrame(bytes);
          });
    }
  }

  @Override
  public void pageStarted(String started, String original) {
    main.post(
        () -> {
          if (destroyed) return;
          url = started;
          loadPending = false;
          String[] synthetic = historyUrl;
          if (synthetic != null && synthetic[0].equals(started)) {
            originalUrl = synthetic[1];
          } else {
            originalUrl = original;
          }
          historyUrl = null;
          title = "";
          WebViewClient now = client;
          if (now != null) now.onPageStarted(view, started, null);
          WebViews.event("navigate", describe());
        });
  }

  @Override
  public void historyChanged(String now, boolean sameDocument) {
    boolean reload = reloading && !sameDocument;
    // A new same-document entry's original URL is its own; back or forward to one, its stored one.
    afterHistory(
        sameDocument ? now : null,
        () -> {
          if (!sameDocument) reloading = false;
          url = now;
          WebViewClient c = client;
          if (c != null) c.doUpdateVisitedHistory(view, now, reload);
          if (sameDocument) {
            JSONObject body = describe();
            put(body, "sameDocument", true);
            WebViews.event("navigate", body);
          }
        });
  }

  /**
   * [then] on the main thread once the history is read again, so {@code canGoBack} is right in
   * the callbacks that follow a navigation. Asked from the receiver thread without waiting; the
   * answers come in the order asked.
   */
  private void afterHistory(Runnable then) {
    afterHistory(null, then);
  }

  /** {@link #afterHistory(Runnable)}; a new history entry's original URL is [newEntry]. */
  private void afterHistory(String newEntry, Runnable then) {
    WebViewTab now = tab;
    if (now == null) {
      main.post(then);
      return;
    }
    now.historySoon()
        .whenComplete(
            (read, error) ->
                main.post(
                    () -> {
                      if (destroyed) return;
                      if (read != null) {
                        history = read;
                        canGoBack = canGo(-1);
                        canGoForward = canGo(1);
                        rememberOriginal(read, newEntry);
                      }
                      then.run();
                    }));
  }

  @Override
  public void pageFinished(String finished) {
    run(this::refreshMetrics);
    afterHistory(
        () -> {
          progress = 100;
          WebChromeClient c = chrome;
          if (c != null) c.onProgressChanged(view, 100);
          WebViewClient now = client;
          if (now != null) now.onPageFinished(view, finished);
          WebViews.event("loaded", describe());
        });
  }

  @Override
  public void progress(int percent) {
    main.post(
        () -> {
          if (destroyed || percent == 100) return;
          progress = percent;
          WebChromeClient c = chrome;
          if (c != null) c.onProgressChanged(view, percent);
        });
  }

  @Override
  public void title(String now) {
    main.post(
        () -> {
          if (destroyed) return;
          title = now;
          WebChromeClient c = chrome;
          if (c != null) c.onReceivedTitle(view, now);
          WebViews.event("title", describe());
        });
  }

  @Override
  public void console(String level, String message, String source, int line) {
    main.post(
        () -> {
          if (destroyed) return;
          ConsoleMessage.MessageLevel messageLevel =
              switch (level) {
                case "error" -> ConsoleMessage.MessageLevel.ERROR;
                case "warning" -> ConsoleMessage.MessageLevel.WARNING;
                case "debug" -> ConsoleMessage.MessageLevel.DEBUG;
                default -> ConsoleMessage.MessageLevel.LOG;
              };
          WebChromeClient c = chrome;
          boolean handled =
              c != null && c.onConsoleMessage(new ConsoleMessage(message, source, line, messageLevel));
          if (!handled) {
            Log.i(
                "chromium",
                "[INFO:CONSOLE(" + line + ")] \"" + message + "\", source: " + source + " (" + line
                    + ")");
          }
          JSONObject body = describe();
          put(body, "level", level);
          put(body, "message", message.length() > 2000 ? message.substring(0, 2000) + "…" : message);
          put(body, "source", source);
          put(body, "line", line);
          WebViews.event("console", body);
        });
  }

  @Override
  public void dialog(String type, String message, String defaultPrompt, String pageUrl) {
    main.post(() -> openDialog(type, message, defaultPrompt, pageUrl));
  }

  private void openDialog(String type, String message, String defaultPrompt, String pageUrl) {
    JSONObject body = describe();
    put(body, "type", type);
    put(body, "message", message);
    WebViews.event("dialog", body);
    WebChromeClient c = chrome;
    if (c == null || destroyed) {
      // A WebView without a chrome client shows no dialogs: as dismissed.
      run(t -> t.answerDialog(!"confirm".equals(type) && !"prompt".equals(type), null));
      return;
    }
    JsResult result;
    try {
      result = jsResult("prompt".equals(type));
    } catch (ReflectiveOperationException e) {
      run(t -> t.answerDialog(false, null));
      return;
    }
    boolean handled =
        switch (type) {
          case "alert" -> c.onJsAlert(view, pageUrl, message, result);
          case "confirm" -> c.onJsConfirm(view, pageUrl, message, result);
          case "prompt" ->
              c.onJsPrompt(view, pageUrl, message, defaultPrompt, (JsPromptResult) result);
          default -> c.onJsBeforeUnload(view, pageUrl, message, result);
        };
    if (!handled) defaultDialog(type, message, defaultPrompt, pageUrl, result);
  }

  /** A {@link JsResult} whose answer goes back to the page ({@code Page.handleJavaScriptDialog}). */
  private JsResult jsResult(boolean prompt) throws ReflectiveOperationException {
    Class<?> receiverType = Class.forName("android.webkit.JsResult$ResultReceiver");
    Object receiver =
        Proxy.newProxyInstance(
            receiverType.getClassLoader(),
            new Class<?>[] {receiverType},
            (proxy, method, args) -> {
              if (!"onJsResultComplete".equals(method.getName())) {
                return method.getName().equals("hashCode")
                    ? System.identityHashCode(proxy)
                    : method.getName().equals("equals") ? proxy == args[0] : null;
              }
              JsResult done = (JsResult) args[0];
              boolean ok = (Boolean) JsResult.class.getMethod("getResult").invoke(done);
              String text =
                  done instanceof JsPromptResult
                      ? (String) JsPromptResult.class.getMethod("getStringResult").invoke(done)
                      : null;
              run(t -> t.answerDialog(ok, ok ? text : null));
              return null;
            });
    Class<?> type = prompt ? JsPromptResult.class : JsResult.class;
    return (JsResult) type.getConstructor(receiverType).newInstance(receiver);
  }

  /** The dialog a device's WebView shows when the chrome client leaves it: OK, Cancel, a field. */
  private void defaultDialog(
      String type, String message, String defaultPrompt, String pageUrl, JsResult result) {
    Activity activity = activity(view.getContext());
    if (activity == null || activity.isFinishing()) {
      result.cancel();
      return;
    }
    String origin = pageUrl;
    try {
      Uri uri = Uri.parse(pageUrl);
      if (uri.getHost() != null) origin = uri.getScheme() + "://" + uri.getHost();
    } catch (RuntimeException e) {
      // As it is.
    }
    AlertDialog.Builder builder =
        new AlertDialog.Builder(activity)
            .setTitle("The page at \"" + origin + "\" says")
            .setMessage(message)
            .setOnCancelListener(d -> result.cancel());
    EditText field = null;
    if ("prompt".equals(type)) {
      field = new EditText(activity);
      field.setText(defaultPrompt);
      builder.setView(field);
    }
    EditText input = field;
    builder.setPositiveButton(
        android.R.string.ok,
        (d, which) -> {
          if (input != null) ((JsPromptResult) result).confirm(input.getText().toString());
          else result.confirm();
        });
    if (!"alert".equals(type)) {
      builder.setNegativeButton(android.R.string.cancel, (d, which) -> result.cancel());
    }
    builder.show();
  }

  private static Activity activity(Context context) {
    while (context instanceof ContextWrapper wrapper) {
      if (context instanceof Activity activity) return activity;
      context = wrapper.getBaseContext();
    }
    return null;
  }

  @Override
  public void request(WebViewTab.Request request) {
    switch (request.kind) {
      case BRIDGE -> bridgeThread.execute(() -> answerBridge(request));
      case NAVIGATION -> main.post(() -> navigation(request));
      default -> io.execute(() -> serve(request));
    }
  }

  private void answerBridge(WebViewTab.Request request) {
    JSONObject answer = new JSONObject();
    try {
      put(answer, "value", callBridge(request.postData == null ? "{}" : request.postData));
    } catch (Exception e) {
      put(answer, "error", String.valueOf(e.getMessage()));
    }
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Content-Type", "application/json");
    headers.put("Access-Control-Allow-Origin", "*");
    headers.put("Cache-Control", "no-store");
    request.fulfill(200, "OK", headers, utf8(answer.toString()));
  }

  /** The page's own navigation of its main frame: the client's to take over, or it goes on. */
  private void navigation(WebViewTab.Request request) {
    if (destroyed) {
      request.fail("Aborted");
      return;
    }
    WebViewTab.Resource resource = request.resource;
    boolean taken =
        shouldOverride(resource.url, resource.method, request.redirect, true, resource.hasGesture);
    if (taken) {
      request.fail("Aborted");
    } else {
      io.execute(() -> serve(request));
    }
  }

  /** {@code shouldOverrideUrlLoading}, or without a client what a device's WebView does. */
  private boolean shouldOverride(
      String target, String method, boolean redirect, boolean mainFrame, boolean gesture) {
    JSONObject body = describe();
    put(body, "to", target);
    WebViewClient c = client;
    boolean taken;
    if (c != null) {
      taken =
          c.shouldOverrideUrlLoading(
              view, new Request(target, method, Map.of(), mainFrame, redirect, gesture));
    } else {
      // No client: the system picks what opens the URL, as Chromium's default client asks it to.
      taken = startIntent(target);
    }
    put(body, "overridden", taken);
    WebViews.event("override", body);
    return taken;
  }

  private boolean startIntent(String target) {
    try {
      Intent intent = Intent.parseUri(target, Intent.URI_INTENT_SCHEME);
      intent.addCategory(Intent.CATEGORY_BROWSABLE);
      intent.setComponent(null);
      intent.setSelector(null);
      intent.putExtra("com.android.browser.application_id", view.getContext().getPackageName());
      view.getContext().startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      return true;
    } catch (java.net.URISyntaxException | ActivityNotFoundException | SecurityException e) {
      return false;
    }
  }

  /** A paused request, on an IO thread: intercepted, an asset, the app's own data, or the net. */
  private void serve(WebViewTab.Request request) {
    WebViewTab.Resource resource = request.resource;
    WebViewClient c = client;
    if (c != null
        && (overrides(c, "shouldInterceptRequest", WebResourceRequest.class)
            || overrides(c, "shouldInterceptRequest", String.class))) {
      WebResourceResponse response;
      try {
        response =
            c.shouldInterceptRequest(
                view,
                new Request(
                    resource.url,
                    resource.method,
                    headerMap(resource.headers),
                    resource.mainFrame,
                    request.redirect,
                    resource.hasGesture));
      } catch (RuntimeException e) {
        System.err.println("webview " + id + ": shouldInterceptRequest threw " + e);
        response = null;
      }
      if (response != null) {
        fulfill(request, response);
        return;
      }
    }
    if (resource.url.startsWith("file:///android_")) {
      asset(request);
    } else if (request.loadBody != null) {
      request.fulfill(200, "OK", Map.of("Content-Type", request.loadMimeType), request.loadBody);
    } else {
      request.proceedLoad();
    }
  }

  private void fulfill(WebViewTab.Request request, WebResourceResponse response) {
    Map<String, String> headers = new LinkedHashMap<>();
    if (response.getResponseHeaders() != null) headers.putAll(response.getResponseHeaders());
    if (response.getMimeType() != null) {
      String encoding = response.getEncoding();
      headers.putIfAbsent(
          "Content-Type",
          response.getMimeType()
              + (encoding == null || encoding.isEmpty() ? "" : "; charset=" + encoding));
    }
    byte[] body;
    try (InputStream data = response.getData()) {
      if (data == null) {
        request.fulfill(404, "Not Found", headers, new byte[0]);
        return;
      }
      body = readAll(data);
    } catch (IOException e) {
      request.fail("Failed");
      return;
    }
    int status = response.getStatusCode() == 0 ? 200 : response.getStatusCode();
    request.fulfill(status, response.getReasonPhrase(), headers, body);
  }

  /** {@code file:///android_asset/…} from the APK's assets, {@code android_res} from resources. */
  private void asset(WebViewTab.Request request) {
    Uri uri = Uri.parse(request.resource.url);
    String path = uri.getPath() == null ? "" : uri.getPath();
    Context context = view.getContext();
    byte[] body = null;
    try {
      if (path.startsWith("/android_asset/")) {
        try (InputStream in = context.getAssets().open(path.substring("/android_asset/".length()))) {
          body = readAll(in);
        }
      } else if (path.startsWith("/android_res/")) {
        String[] parts = path.substring("/android_res/".length()).split("/", 2);
        if (parts.length == 2) {
          String name = parts[1].contains(".") ? parts[1].substring(0, parts[1].indexOf('.')) : parts[1];
          String type = parts[0].contains("-") ? parts[0].substring(0, parts[0].indexOf('-')) : parts[0];
          int res = context.getResources().getIdentifier(name, type, context.getPackageName());
          if (res != 0) {
            try (InputStream in = context.getResources().openRawResource(res)) {
              body = readAll(in);
            }
          }
        }
      }
    } catch (IOException | RuntimeException e) {
      body = null;
    }
    if (body == null) {
      request.fail("Failed");
      return;
    }
    String mime = mimeType(path);
    request.fulfill(200, "OK", Map.of("Content-Type", mime), body);
  }

  static String mimeType(String path) {
    String lower = path.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
    if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "text/javascript";
    if (lower.endsWith(".css")) return "text/css";
    if (lower.endsWith(".json")) return "application/json";
    if (lower.endsWith(".svg")) return "image/svg+xml";
    if (lower.endsWith(".wasm")) return "application/wasm";
    String guessed = URLConnection.guessContentTypeFromName(path);
    return guessed == null ? "application/octet-stream" : guessed;
  }

  @Override
  public void external(String target, boolean redirect, boolean mainFrame) {
    main.post(
        () -> {
          if (destroyed) return;
          boolean taken = shouldOverride(target, "GET", redirect, mainFrame, !redirect);
          if (!taken && mainFrame) {
            failed(
                new WebViewTab.Resource(target, "GET", null, true, false),
                "net::ERR_UNKNOWN_URL_SCHEME");
          }
        });
  }

  @Override
  public void bridge(String payload) {
    bridgeThread.execute(
        () -> {
          try {
            callBridge(payload);
          } catch (Exception e) {
            System.err.println("webview " + id + ": @JavascriptInterface call failed: " + e);
          }
        });
  }

  @Override
  public void loadResource(String resource) {
    main.post(
        () -> {
          WebViewClient c = client;
          if (c != null && !destroyed) c.onLoadResource(view, resource);
        });
  }

  @Override
  public void failed(WebViewTab.Resource resource, String error) {
    main.post(
        () -> {
          if (destroyed) return;
          if (resource.mainFrame) loadPending = false;
          int code = errorCode(error, resource.url);
          WebViewClient c = client;
          if (c != null) {
            c.onReceivedError(
                view,
                new Request(
                    resource.url, resource.method, headerMap(resource.headers), resource.mainFrame,
                    false, resource.hasGesture),
                new SimulatorWebResourceError(code, error));
          }
          if (resource.mainFrame) {
            JSONObject body = describe();
            put(body, "to", resource.url);
            put(body, "error", error);
            put(body, "code", code);
            WebViews.event("error", body);
          }
        });
  }

  /** Chromium's {@code net::ERR_…} as {@link WebViewClient}'s {@code ERROR_…} code. */
  static int errorCode(String error, String url) {
    String name = error == null ? "" : error.replace("net::", "");
    if (url != null && url.startsWith("file:///android_") && name.equals("ERR_FAILED")) {
      return WebViewClient.ERROR_FILE_NOT_FOUND;
    }
    return switch (name) {
      case "ERR_NAME_NOT_RESOLVED", "ERR_INTERNET_DISCONNECTED", "ERR_NAME_RESOLUTION_FAILED" ->
          WebViewClient.ERROR_HOST_LOOKUP;
      case "ERR_CONNECTION_REFUSED", "ERR_CONNECTION_FAILED", "ERR_ADDRESS_UNREACHABLE",
          "ERR_CONNECTION_RESET", "ERR_CONNECTION_CLOSED", "ERR_CONNECTION_ABORTED" ->
          WebViewClient.ERROR_CONNECT;
      case "ERR_TIMED_OUT", "ERR_CONNECTION_TIMED_OUT" -> WebViewClient.ERROR_TIMEOUT;
      case "ERR_UNKNOWN_URL_SCHEME" -> WebViewClient.ERROR_UNSUPPORTED_SCHEME;
      case "ERR_TOO_MANY_REDIRECTS" -> WebViewClient.ERROR_REDIRECT_LOOP;
      case "ERR_INVALID_URL", "ERR_UNSAFE_PORT", "ERR_DISALLOWED_URL_SCHEME" ->
          WebViewClient.ERROR_BAD_URL;
      case "ERR_FILE_NOT_FOUND" -> WebViewClient.ERROR_FILE_NOT_FOUND;
      default ->
          name.startsWith("ERR_CERT") || name.startsWith("ERR_SSL")
              ? WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
              : WebViewClient.ERROR_UNKNOWN;
    };
  }

  @Override
  public void httpError(
      WebViewTab.Resource resource, int status, String reason, String mimeType, JSONObject headers) {
    main.post(
        () -> {
          WebViewClient c = client;
          if (c == null || destroyed) return;
          WebResourceResponse response =
              new WebResourceResponse(
                  mimeType,
                  null,
                  status,
                  reason == null || reason.isEmpty() ? "Error" : reason,
                  headerMap(headers),
                  null);
          c.onReceivedHttpError(
              view,
              new Request(
                  resource.url, resource.method, headerMap(resource.headers), resource.mainFrame,
                  false, resource.hasGesture),
              response);
        });
  }

  @Override
  public void closed() {
    main.post(() -> WebViews.event("crashed", describe()));
  }

  // -------------------------------------------------------------------------------------------

  /** {@code id}, {@code url} and {@code title} of the page, and the view's state. */
  JSONObject describe() {
    JSONObject json = new JSONObject();
    put(json, "tab", id);
    put(json, "url", url == null ? JSONObject.NULL : url);
    if (!title.isEmpty()) put(json, "title", title);
    return json;
  }

  /** The {@code webview} command's entry for this page. */
  /** Whether the view is on screen: attached, shown, in a visible window and laid out. */
  boolean shown() {
    return painting;
  }

  JSONObject state() {
    JSONObject json = describe();
    put(json, "progress", progress);
    put(json, "canGoBack", canGoBack);
    put(json, "attached", view.isAttachedToWindow());
    put(json, "shown", painting);
    put(json, "width", view.getWidth());
    put(json, "height", view.getHeight());
    put(json, "engine", tab != null);
    put(json, "interfaces", new JSONArray(new ArrayList<>(interfaces.keySet())));
    return json;
  }

  /** [script]'s value as {@code evaluateJavascript} would hand it back, waiting for it. */
  String evaluateNow(String script, long timeoutMs) throws Exception {
    // Sent from here, not queued behind the engine thread's calls: one of those may be waiting
    // on a request the main thread answers (shouldOverrideUrlLoading), and this holds the main
    // thread.
    WebViewTab now = tab;
    if (now == null) throw new IllegalStateException("the page has no engine");
    return now.evaluate(script).get(timeoutMs, TimeUnit.MILLISECONDS);
  }

  void userAgent(String userAgent) {
    run(t -> t.userAgent(userAgent));
  }

  void networkBlocked(boolean block) {
    run(t -> t.networkBlocked(block));
  }

  void acceptCookies(boolean accept) {
    run(t -> t.acceptCookies(accept));
  }

  void wideViewPort(boolean wide) {
    run(t -> t.wideViewPort(wide));
  }

  void scriptsEnabled(boolean enabled) {
    run(t -> t.scriptsEnabled(enabled));
  }

  void textZoom(int percent) {
    String css = "html{-webkit-text-size-adjust:" + percent + "% !important}";
    String script =
        "(() => { const s = document.createElement('style'); s.textContent = "
            + JSONObject.quote(css)
            + "; (document.head || document.documentElement).appendChild(s); })()";
    run(
        t -> {
          t.addScript("document.addEventListener('DOMContentLoaded', () => " + script + ")");
          t.evaluate(script);
        });
  }

  private static Map<String, String> headerMap(JSONObject headers) {
    Map<String, String> map = new LinkedHashMap<>();
    if (headers == null) return map;
    java.util.Iterator<String> names = headers.keys();
    while (names.hasNext()) {
      String name = names.next();
      map.put(name, headers.optString(name));
    }
    return map;
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[16384];
    for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
    return out.toByteArray();
  }

  private static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static void put(JSONObject json, String key, Object value) {
    try {
      json.put(key, value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The page's {@link WebViewTab.Client}: this handler, held weakly, so the connection's listeners
   * keep no WebView alive. Once the WebView is gone, its requests go on and its events are dropped.
   */
  private static final class WeakClient implements WebViewTab.Client {
    private final java.lang.ref.WeakReference<WebViewProviderHandler> handler;

    WeakClient(WebViewProviderHandler handler) {
      this.handler = new java.lang.ref.WeakReference<>(handler);
    }

    private WebViewProviderHandler get() {
      return handler.get();
    }

    @Override
    public void frame(byte[] jpeg, JSONObject metadata) {
      WebViewProviderHandler h = get();
      if (h != null) h.frame(jpeg, metadata);
    }

    @Override
    public void pageStarted(String url, String originalUrl) {
      WebViewProviderHandler h = get();
      if (h != null) h.pageStarted(url, originalUrl);
    }

    @Override
    public void historyChanged(String url, boolean sameDocument) {
      WebViewProviderHandler h = get();
      if (h != null) h.historyChanged(url, sameDocument);
    }

    @Override
    public void pageFinished(String url) {
      WebViewProviderHandler h = get();
      if (h != null) h.pageFinished(url);
    }

    @Override
    public void progress(int percent) {
      WebViewProviderHandler h = get();
      if (h != null) h.progress(percent);
    }

    @Override
    public void title(String title) {
      WebViewProviderHandler h = get();
      if (h != null) h.title(title);
    }

    @Override
    public void console(String level, String message, String source, int line) {
      WebViewProviderHandler h = get();
      if (h != null) h.console(level, message, source, line);
    }

    @Override
    public void dialog(String type, String message, String defaultPrompt, String url) {
      WebViewProviderHandler h = get();
      if (h != null) h.dialog(type, message, defaultPrompt, url);
    }

    @Override
    public void request(WebViewTab.Request request) {
      WebViewProviderHandler h = get();
      if (h != null) h.request(request);
      else request.proceed();
    }

    @Override
    public void external(String url, boolean redirect, boolean mainFrame) {
      WebViewProviderHandler h = get();
      if (h != null) h.external(url, redirect, mainFrame);
    }

    @Override
    public void bridge(String payload) {
      WebViewProviderHandler h = get();
      if (h != null) h.bridge(payload);
    }

    @Override
    public void loadResource(String url) {
      WebViewProviderHandler h = get();
      if (h != null) h.loadResource(url);
    }

    @Override
    public void failed(WebViewTab.Resource resource, String error) {
      WebViewProviderHandler h = get();
      if (h != null) h.failed(resource, error);
    }

    @Override
    public void httpError(
        WebViewTab.Resource resource, int status, String reason, String mimeType, JSONObject headers) {
      WebViewProviderHandler h = get();
      if (h != null) h.httpError(resource, status, reason, mimeType, headers);
    }

    @Override
    public void closed() {
      WebViewProviderHandler h = get();
      if (h != null) h.closed();
    }

    @Override
    public void refusedCookie() {
      // The jar's, not this WebView's: reported even when the view has gone.
      SimulatorCookieManager.get().refusedCookieArrived();
    }
  }

  /** A request as the {@link WebViewClient} sees it. */
  static final class Request implements WebResourceRequest {
    private final Uri url;
    private final String method;
    private final Map<String, String> headers;
    private final boolean mainFrame;
    private final boolean redirect;
    private final boolean gesture;

    Request(
        String url,
        String method,
        Map<String, String> headers,
        boolean mainFrame,
        boolean redirect,
        boolean gesture) {
      this.url = Uri.parse(url);
      this.method = method == null ? "GET" : method;
      this.headers = headers == null ? Map.of() : headers;
      this.mainFrame = mainFrame;
      this.redirect = redirect;
      this.gesture = gesture;
    }

    @Override
    public Uri getUrl() {
      return url;
    }

    @Override
    public boolean isForMainFrame() {
      return mainFrame;
    }

    @Override
    public boolean isRedirect() {
      return redirect;
    }

    @Override
    public boolean hasGesture() {
      return gesture;
    }

    @Override
    public String getMethod() {
      return method;
    }

    @Override
    public Map<String, String> getRequestHeaders() {
      return headers;
    }
  }

  private static final class HistoryItem extends WebHistoryItem {
    private final String url;
    private final String title;

    HistoryItem(String url, String title) {
      this.url = url;
      this.title = title;
    }

    @Override
    public String getUrl() {
      return url;
    }

    @Override
    public String getOriginalUrl() {
      return url;
    }

    @Override
    public String getTitle() {
      return title;
    }

    @Override
    public Bitmap getFavicon() {
      return null;
    }

    @Override
    protected HistoryItem clone() {
      return new HistoryItem(url, title);
    }
  }

  private static final class BackForwardList extends WebBackForwardList {
    private final List<WebHistoryItem> items;
    private final int current;

    BackForwardList(List<WebHistoryItem> items, int current) {
      this.items = items;
      this.current = current;
    }

    @Override
    public WebHistoryItem getCurrentItem() {
      return current >= 0 && current < items.size() ? items.get(current) : null;
    }

    @Override
    public int getCurrentIndex() {
      return current;
    }

    @Override
    public WebHistoryItem getItemAtIndex(int index) {
      return index >= 0 && index < items.size() ? items.get(index) : null;
    }

    @Override
    public int getSize() {
      return items.size();
    }

    @Override
    protected BackForwardList clone() {
      return new BackForwardList(items, current);
    }
  }
}
