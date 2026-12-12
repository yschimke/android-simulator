package ee.schimke.composeai.simulator;

import ee.schimke.composeai.chromium.Cdp;
import ee.schimke.composeai.chromium.Chromium;
import ee.schimke.composeai.chromium.ExternalNavigations;
import ee.schimke.composeai.chromium.WebSchemes;
import static ee.schimke.composeai.simulator.ChromiumTab.json;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The page of one {@code android.webkit.WebView}: a target of {@link Chromium} in the browser
 * context every WebView of the app shares ({@link #context}), so they share cookies and storage as
 * a WebView's profile does, apart from the device browser's. It is the engine under {@link
 * WebViewProviderHandler}: sized and scaled as the view ({@code Emulation.setDeviceMetricsOverride},
 * mobile, touch), painted through {@code Page.startScreencast} while the view is shown, driven by
 * its touches and keys ({@code Input.*}).
 *
 * <p>What a {@code WebViewClient} decides goes through {@code Fetch}: every document request of the
 * main frame the page starts (a link, a script's {@code location}, a form, a server's redirect) is
 * paused and handed to {@link Client#request}, which continues, fulfils or fails it. A navigation to
 * a scheme that is not the web's never reaches Chromium's own handling (the device browser's guard,
 * {@link ExternalNavigations#GUARD_SCRIPT}) and comes to {@link Client#external}. {@code
 * file:///android_asset/} and the Java bridge's synchronous calls are paused the same way; with
 * {@link #interceptAll} so is every request, for {@code shouldInterceptRequest}.
 *
 * <p>Every method but the getters must be called on one thread, the WebView's own engine thread:
 * none holds a lock, so the CDP receiver thread never waits on one. {@link Client}'s methods are
 * called on the receiver thread and must not block.
 */
final class WebViewTab implements AutoCloseable {

  /** What the page does. Called on the connection's events thread: post or send, never wait for an answer. */
  interface Client {
    /** A new picture of the viewport (JPEG) and its scroll metadata. */
    void frame(byte[] jpeg, JSONObject metadata);

    /**
     * The main frame committed a new document at [url], which its navigation asked for as
     * [originalUrl] (before any server redirect).
     */
    void pageStarted(String url, String originalUrl);

    /** The main frame's URL is now [url], in a new document or the same one. */
    void historyChanged(String url, boolean sameDocument);

    /** The main frame's document finished loading ({@code load}). */
    void pageFinished(String url);

    /** Load progress, 0 to 100. */
    void progress(int percent);

    void title(String title);

    /** A {@code console} call or an uncaught exception: [level] is log, debug, warning or error. */
    void console(String level, String message, String source, int line);

    /** {@code alert}, {@code confirm}, {@code prompt} or {@code beforeunload}; answer it. */
    void dialog(String type, String message, String defaultPrompt, String url);

    /** A request paused for the client; it must answer it once. */
    void request(Request request);

    /** A navigation to a URL the web does not serve (an app's scheme), stopped. */
    void external(String url, boolean redirect, boolean mainFrame);

    /** The page called the Java bridge's binding with [payload]. */
    void bridge(String payload);

    /** A request the page made: {@code onLoadResource}. */
    void loadResource(String url);

    /** A request failed: [error] is Chromium's {@code net::ERR_…} text. */
    void failed(Resource resource, String error);

    /** A response with status 400 or more. */
    void httpError(Resource resource, int status, String reason, String mimeType, JSONObject headers);

    /** The page's renderer or the browser went away. */
    void closed();

    /**
     * A response set a cookie while cookies are refused ({@link #acceptCookies}): Chromium kept it
     * before DevTools saw the response, so the context's cookies are to be cleared again.
     */
    default void refusedCookie() {}
  }

  /** A request the page made, as the WebView reports it. */
  static final class Resource {
    final String url;
    final String method;
    final JSONObject headers;
    final boolean mainFrame;
    final boolean hasGesture;

    Resource(String url, String method, JSONObject headers, boolean mainFrame, boolean hasGesture) {
      this.url = url;
      this.method = method;
      this.headers = headers == null ? new JSONObject() : headers;
      this.mainFrame = mainFrame;
      this.hasGesture = hasGesture;
    }
  }

  /** Why a request is paused. */
  enum Kind {
    /** A document request of the main frame that the page started: shouldOverrideUrlLoading. */
    NAVIGATION,
    /** A document request of the main frame that the app started (loadUrl, reload, history). */
    LOAD,
    /** A synchronous call of the Java bridge ({@link #BRIDGE_PATH}). */
    BRIDGE,
    /** Anything else: an asset, or any request while {@link #interceptAll}. */
    RESOURCE
  }

  /** A request paused at {@code Fetch.requestPaused}'s request stage, for the client to answer. */
  final class Request {
    final String id;
    final Kind kind;
    final Resource resource;
    final boolean redirect;
    final String resourceType;
    final String postData;
    /** For a {@link Kind#LOAD}: the headers loadUrl gave, and the body loadDataWithBaseURL gave. */
    final Map<String, String> loadHeaders;

    final byte[] loadBody;
    final String loadMimeType;
    final byte[] loadPost;
    private final Load load;

    Request(
        String id,
        Kind kind,
        Resource resource,
        boolean redirect,
        String resourceType,
        String postData,
        Load load) {
      this.id = id;
      this.kind = kind;
      this.resource = resource;
      this.redirect = redirect;
      this.resourceType = resourceType;
      this.postData = postData;
      this.load = load;
      this.loadHeaders = load == null ? Map.of() : load.headers;
      this.loadBody = load == null ? null : load.body;
      this.loadMimeType = load == null ? null : load.mimeType;
      this.loadPost = load == null ? null : load.post;
    }

    /** This request, with [gesture] as whether a person's gesture started it. */
    Request withGesture(boolean gesture) {
      Resource with =
          new Resource(resource.url, resource.method, resource.headers, resource.mainFrame, gesture);
      return new Request(id, kind, with, redirect, resourceType, postData, load);
    }

    /** Goes on as the app's load asked: with its headers, and posting its body if it has one. */
    void proceedLoad() {
      proceed(loadHeaders, loadPost);
    }

    /** Goes on as it was, with [extraHeaders] added. */
    void proceed(Map<String, String> extraHeaders) {
      proceed(extraHeaders, null);
    }

    private void proceed(Map<String, String> extraHeaders, byte[] post) {
      JSONObject params = json("requestId", id);
      if (post != null) {
        put(params, "method", "POST");
        put(params, "postData", Base64.getEncoder().encodeToString(post));
        if (extraHeaders == null || extraHeaders.isEmpty()) {
          extraHeaders = Map.of("Content-Type", "application/x-www-form-urlencoded");
        }
      }
      if (extraHeaders != null && !extraHeaders.isEmpty()) {
        Map<String, String> merged = new LinkedHashMap<>();
        Iterator<String> names = resource.headers.keys();
        while (names.hasNext()) {
          String name = names.next();
          merged.put(name, resource.headers.optString(name));
        }
        merged.putAll(extraHeaders);
        JSONArray list = new JSONArray();
        for (Map.Entry<String, String> header : merged.entrySet()) {
          list.put(json("name", header.getKey(), "value", header.getValue()));
        }
        put(params, "headers", list);
      }
      cdp.send(session, "Fetch.continueRequest", params);
    }

    void proceed() {
      proceed(null);
    }

    /** Answered with [body], as a server would. */
    void fulfill(int status, String reason, Map<String, String> headers, byte[] body) {
      JSONArray list = new JSONArray();
      if (headers != null) {
        for (Map.Entry<String, String> header : headers.entrySet()) {
          list.put(json("name", header.getKey(), "value", header.getValue()));
        }
      }
      JSONObject params =
          json(
              "requestId",
              id,
              "responseCode",
              status,
              "responseHeaders",
              list,
              "body",
              Base64.getEncoder().encodeToString(body == null ? new byte[0] : body));
      if (reason != null && !reason.isEmpty()) put(params, "responsePhrase", reason);
      cdp.send(session, "Fetch.fulfillRequest", params);
    }

    /** Never sent: [reason] is a {@code Network.ErrorReason} ({@code Aborted}, {@code Failed}…). */
    void fail(String reason) {
      cdp.send(session, "Fetch.failRequest", json("requestId", id, "errorReason", reason));
    }
  }

  /** What the app asked to load: a document request of the main frame it started. */
  static final class Load {
    final Map<String, String> headers;
    final byte[] body;
    final String mimeType;
    final byte[] post;

    Load(Map<String, String> headers, byte[] body, String mimeType) {
      this(headers, body, mimeType, null);
    }

    /** [post]: {@code postUrl}'s body, sent as a form's. */
    Load(Map<String, String> headers, byte[] body, String mimeType, byte[] post) {
      this.headers = headers == null ? Map.of() : headers;
      this.body = body;
      this.mimeType = mimeType;
      this.post = post;
    }
  }

  /** The path of the Java bridge's synchronous calls, same-origin for an http(s) page. */
  static final String BRIDGE_PATH = "/__simulator_java_bridge__";

  /** The origin of the Java bridge's synchronous calls from a page that is not http(s). */
  static final String BRIDGE_ORIGIN = "http://simulator-java-bridge.invalid";

  /**
   * Where {@code file:///android_asset/} and {@code file:///android_res/} load from in Chromium:
   * {@code Fetch} cannot pause a {@code file:} load, so the page is at this origin instead, which
   * no network serves, and every URL is mapped back before the app sees it ({@link #toApp}).
   */
  static final String ASSET_ORIGIN = "https://android-asset.invalid";

  private static final String FILE_ASSETS = "file:///android_";

  /** [url] as Chromium loads it. */
  static String toEngine(String url) {
    if (url != null && url.startsWith(FILE_ASSETS)) {
      return ASSET_ORIGIN + "/" + url.substring(FILE_ASSETS.length());
    }
    return url;
  }

  /** [url] as the app knows it. */
  static String toApp(String url) {
    if (url != null && url.startsWith(ASSET_ORIGIN + "/")) {
      return FILE_ASSETS + url.substring(ASSET_ORIGIN.length() + 1);
    }
    return url;
  }

  /** The binding the Java bridge's methods returning nothing call. */
  static final String BRIDGE_BINDING = "__simulatorJavaBridge";

  /** The binding {@link #TITLE_SCRIPT} calls with the page's new title. */
  static final String TITLE_BINDING = "__simulatorTitle";

  /**
   * Reports the main frame's {@code document.title} whenever it changes (not an iframe's, which
   * {@code getTitle()} never reports), not only at a load: a device's WebView
   * updates {@code getTitle()} and calls {@code onReceivedTitle} as soon as the page sets it, which
   * a Turbo visit (history.pushState, then a new title) relies on.
   */
  static final String TITLE_SCRIPT =
      "(() => {\n"
          + "  const post = globalThis."
          + TITLE_BINDING
          + ";\n"
          + "  if (typeof post !== 'function' || window !== window.top) return;\n"
          + "  let last = null;\n"
          + "  const check = () => {\n"
          + "    const now = document.title;\n"
          + "    if (now !== last) { last = now; if (now) post(now); }\n"
          + "  };\n"
          + "  new MutationObserver(check)\n"
          + "      .observe(document, {subtree: true, childList: true, characterData: true});\n"
          + "})();";

  static final int JPEG_QUALITY = 80;

  private static String context;

  private final Chromium browser;
  private final Cdp cdp;
  private final String targetId;
  private final String session;
  private final Client client;
  private final Cdp.Listener sessionListener = this::event;
  private final Cdp.Listener browserListener = this::browserEvent;
  private final Map<String, Resource> requests = new java.util.concurrent.ConcurrentHashMap<>();
  /** Each main-frame navigation's first URL, by its loader (its document request's id). */
  private final Map<String, String> originals = new java.util.concurrent.ConcurrentHashMap<>();
  private volatile String mainFrame;
  private volatile String url = "about:blank";
  private volatile String title = "";
  private volatile boolean closed;
  private volatile Load expected;
  private volatile boolean interceptAll;
  private int width;
  private int height;
  private double scale;
  private boolean wide;

  /**
   * Whether the page's default background is opaque. An app's transparent one ({@code
   * setBackgroundColor(TRANSPARENT)}, Markor's note view) is meant to show the view's window
   * through; frames then come as PNG, keeping the alpha a JPEG would turn black.
   */
  private volatile boolean opaque = true;
  private volatile boolean painting;
  /**
   * Whether the screencast the view asked for failed to start: Chromium refuses it while the tab
   * is between documents ("Not attached to an active page"), and it is started again once the main
   * frame has a document.
   */
  private volatile boolean screencastFailed;

  private WebViewTab(Chromium browser, String targetId, String session, Client client) {
    this.browser = browser;
    this.cdp = browser.cdp;
    this.targetId = targetId;
    this.session = session;
    this.client = client;
  }

  /**
   * The browser context every WebView of this JVM's app shares, made on first use: cookies and
   * storage of its own, apart from the device browser's.
   */
  static synchronized String context(Chromium browser) {
    if (context == null) {
      context =
          browser
              .cdp
              .call("", "Target.createBrowserContext", json("disposeOnDetach", Boolean.FALSE))
              .optString("browserContextId");
    }
    return context;
  }

  /** Whether the WebViews' context has been made: until then, cookies are the app's alone. */
  static synchronized String contextIfStarted() {
    return context;
  }

  /** A new page, [width]×[height] CSS pixels at [scale], with [userAgent]. */
  static WebViewTab open(
      Chromium browser, Client client, int width, int height, double scale, String userAgent) {
    Cdp cdp = browser.cdp;
    String targetId =
        cdp.call(
                "",
                "Target.createTarget",
                json("url", "about:blank", "browserContextId", context(browser)))
            .optString("targetId");
    String session =
        cdp.call("", "Target.attachToTarget", json("targetId", targetId, "flatten", Boolean.TRUE))
            .optString("sessionId");
    WebViewTab tab = new WebViewTab(browser, targetId, session, client);
    cdp.listen(session, tab.sessionListener);
    cdp.listen("", tab.browserListener);
    cdp.call(session, "Page.enable", null);
    cdp.call(session, "Network.enable", null);
    cdp.call(session, "Runtime.enable", null);
    cdp.call(session, "Page.setLifecycleEventsEnabled", json("enabled", Boolean.TRUE));
    cdp.call(session, "Runtime.addBinding", json("name", ExternalNavigations.BINDING));
    cdp.call(session, "Runtime.addBinding", json("name", BRIDGE_BINDING));
    cdp.call(session, "Runtime.addBinding", json("name", TITLE_BINDING));
    cdp.call(
        session, "Page.addScriptToEvaluateOnNewDocument", json("source", ExternalNavigations.GUARD_SCRIPT));
    cdp.call(session, "Page.addScriptToEvaluateOnNewDocument", json("source", TITLE_SCRIPT));
    tab.fetchPatterns();
    cdp.call("", "Target.setDiscoverTargets", json("discover", Boolean.TRUE));
    tab.userAgent(userAgent);
    cdp.call(
        session,
        "Emulation.setTouchEmulationEnabled",
        json("enabled", Boolean.TRUE, "maxTouchPoints", 5));
    JSONObject tree = cdp.call(session, "Page.getFrameTree", null);
    tab.mainFrame = tree.optJSONObject("frameTree").optJSONObject("frame").optString("id");
    tab.resize(width, height, scale);
    return tab;
  }

  String url() {
    return url;
  }

  String title() {
    return title;
  }

  boolean isClosed() {
    return closed;
  }

  /** The requests Fetch pauses: documents, assets, the bridge, or with [all] every one. */
  void interceptAll(boolean all) {
    if (all == interceptAll) return;
    interceptAll = all;
    fetchPatterns();
  }

  private void fetchPatterns() {
    JSONArray patterns = new JSONArray();
    if (interceptAll) {
      patterns.put(json("urlPattern", "*", "requestStage", "Request"));
    } else {
      patterns.put(json("urlPattern", "*", "resourceType", "Document", "requestStage", "Request"));
      patterns.put(json("urlPattern", "*" + BRIDGE_PATH + "*", "requestStage", "Request"));
      patterns.put(json("urlPattern", ASSET_ORIGIN + "/*", "requestStage", "Request"));
    }
    // A server's redirect to an app's scheme, stopped before Chromium follows it.
    patterns.put(json("urlPattern", "*", "resourceType", "Document", "requestStage", "Response"));
    cdp.call(session, "Fetch.enable", json("patterns", patterns));
  }

  private volatile boolean cookiesBlocked;

  /**
   * {@code CookieManager.setAcceptCookie} for this page: with [accept] off it keeps none, as a
   * device's WebView then does. {@code document.cookie} is off ({@code
   * Emulation.setDocumentCookieDisabled}), and a response that sets one anyway is reported ({@link
   * Client#refusedCookie}) so the context is cleared after it: Chromium stores a {@code Set-Cookie}
   * before {@code Fetch} sees the response, so it cannot be dropped there. The context holds none
   * to send while cookies are refused ({@link SimulatorCookieManager} holds them).
   */
  void acceptCookies(boolean accept) {
    if (cookiesBlocked == !accept) return;
    cookiesBlocked = !accept;
    cdp.send(session, "Emulation.setDocumentCookieDisabled", json("disabled", !accept));
  }

  void userAgent(String userAgent) {
    if (userAgent == null || userAgent.isEmpty()) return;
    cdp.call(
        session,
        "Emulation.setUserAgentOverride",
        json("userAgent", userAgent, "platform", "Linux armv8l"));
  }

  /** The page's {@code prefers-color-scheme}: dark or light. */
  void colorScheme(boolean dark) {
    cdp.send(
        session,
        "Emulation.setEmulatedMedia",
        json(
            "features",
            new JSONArray()
                .put(json("name", "prefers-color-scheme", "value", dark ? "dark" : "light"))));
  }

  /** {@code blockNetworkLoads}: the page is offline, as a device's WebView then fails a load. */
  void networkBlocked(boolean block) {
    cdp.send(
        session,
        "Network.emulateNetworkConditions",
        json(
            "offline",
            block,
            "latency",
            0,
            "downloadThroughput",
            -1,
            "uploadThroughput",
            -1));
  }

  /** {@code javaScriptEnabled}: off stops the page's scripts, not {@link #evaluate}'s. */
  void scriptsEnabled(boolean enabled) {
    // Answered before returning: a load the app queues next must not start, in the browser,
    // ahead of the switch (the page's scripts would run, or not, against the app's setting).
    try {
      cdp.send(session, "Emulation.setScriptExecutionDisabled", json("value", !enabled))
          .get(5, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      System.err.println("webview: javaScriptEnabled=" + enabled + " not applied: " + e);
    }
  }

  /** The page's background where it draws none ({@code setBackgroundColor}), as ARGB. */
  void background(int argb) {
    boolean wasOpaque = opaque;
    opaque = (argb >>> 24) == 0xff;
    if (opaque != wasOpaque && painting) startScreencast();
    cdp.send(
        session,
        "Emulation.setDefaultBackgroundColorOverride",
        json(
            "color",
            json(
                "r",
                (argb >> 16) & 0xff,
                "g",
                (argb >> 8) & 0xff,
                "b",
                argb & 0xff,
                "a",
                ((argb >>> 24) & 0xff) / 255.0)));
  }

  /** Loads [target], with [load]'s headers, or answered with its body when it has one. */
  void navigate(String target, Load load) {
    expected = load == null ? new Load(null, null, null) : load;
    url = target;
    JSONObject result = cdp.call(session, "Page.navigate", json("url", toEngine(target)));
    String error = result.optString("errorText", "");
    if (!error.isEmpty() && !"net::ERR_ABORTED".equals(error)) {
      expected = null;
      client.failed(new Resource(target, "GET", null, true, false), error);
    }
  }

  void reload() {
    expected = new Load(null, null, null);
    cdp.send(session, "Page.reload", null);
  }

  void stop() {
    expected = null;
    cdp.send(session, "Page.stopLoading", null);
  }

  /** The page's history: {@code entries} of {@code {id, url, title}} and the {@code currentIndex}. */
  JSONObject history() {
    return cdp.call(session, "Page.getNavigationHistory", null);
  }

  /** {@link #history}, without waiting: safe from the receiver thread. */
  CompletableFuture<JSONObject> historySoon() {
    return cdp.send(session, "Page.getNavigationHistory", null);
  }

  /** Moves [steps] in the history; false when there is no such entry. */
  boolean go(int steps) {
    JSONObject history = history();
    JSONArray entries = history.optJSONArray("entries");
    int index = history.optInt("currentIndex") + steps;
    if (entries == null || index < 0 || index >= entries.length()) return false;
    expected = new Load(null, null, null);
    cdp.call(
        session,
        "Page.navigateToHistoryEntry",
        json("entryId", entries.optJSONObject(index).optInt("id")));
    return true;
  }

  void clearHistory() {
    cdp.send(session, "Page.resetNavigationHistory", null);
  }

  /** Runs [source] in every document from the next on, before its own scripts; its identifier. */
  String addScript(String source) {
    return cdp.call(session, "Page.addScriptToEvaluateOnNewDocument", json("source", source))
        .optString("identifier");
  }

  void removeScript(String identifier) {
    cdp.send(session, "Page.removeScriptToEvaluateOnNewDocument", json("identifier", identifier));
  }

  /**
   * [script]'s value as {@code evaluateJavascript} reports it: JSON, {@code null} for {@code
   * undefined}, a function or a thrown exception.
   */
  CompletableFuture<String> evaluate(String script) {
    return cdp.send(
            session,
            "Runtime.evaluate",
            json("expression", script, "returnByValue", Boolean.TRUE, "userGesture", Boolean.TRUE))
        .handle((result, error) -> error == null ? evaluationJson(result) : "null");
  }

  /** {@code Runtime.evaluate}'s [result] as the JSON {@code evaluateJavascript} hands back. */
  static String evaluationJson(JSONObject result) {
    if (result.has("exceptionDetails")) return "null";
    JSONObject value = result.optJSONObject("result");
    if (value != null && !value.has("value") && "-0".equals(value.optString("unserializableValue"))) {
      return "0";
    }
    if (value == null || !value.has("value")) {
      // undefined, a function, a symbol, NaN, Infinity, a BigInt: JSON.stringify's null (or throw).
      return "null";
    }
    StringBuilder out = new StringBuilder();
    stringify(value.opt("value"), out);
    return out.toString();
  }

  /** [value] as {@code JSON.stringify} writes it: no escaped {@code /}, whole numbers bare. */
  static void stringify(Object value, StringBuilder out) {
    if (value == null || value == JSONObject.NULL) {
      out.append("null");
    } else if (value instanceof String s) {
      quote(s, out);
    } else if (value instanceof Number n) {
      // A JavaScript number is a double, however the JSON parser read it (Integer, Long,
      // BigDecimal, BigInteger): 2 ** 60 is 1152921504606847000, as JavaScript prints it.
      out.append(number(n.doubleValue()));
    } else if (value instanceof Boolean) {
      out.append(value);
    } else if (value instanceof JSONArray array) {
      out.append('[');
      for (int i = 0; i < array.length(); i++) {
        if (i > 0) out.append(',');
        stringify(array.opt(i), out);
      }
      out.append(']');
    } else if (value instanceof JSONObject object) {
      out.append('{');
      boolean first = true;
      Iterator<String> keys = object.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        if (!first) out.append(',');
        first = false;
        quote(key, out);
        out.append(':');
        stringify(object.opt(key), out);
      }
      out.append('}');
    } else {
      quote(String.valueOf(value), out);
    }
  }

  /**
   * [d] as JavaScript's {@code Number.prototype.toString} (and so {@code JSON.stringify}) writes
   * it: the shortest digits that round-trip, without a decimal point or exponent from 1e-6 up to
   * 1e21, an exponent ({@code 1e+21}, {@code 1.5e-7}) outside; {@code -0} is {@code 0}, and NaN
   * and the infinities, which JSON has not, {@code null}.
   */
  static String number(double d) {
    if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
    if (d == 0) return "0";
    // The shortest digits that read back as [d], as JavaScript chooses them (Double.toString is
    // not that before JDK 19): the exact value rounded to 1, 2, … 17 significant digits.
    java.math.BigDecimal exact = new java.math.BigDecimal(Math.abs(d));
    java.math.BigDecimal shortest = exact;
    for (int precision = 1; precision <= 17; precision++) {
      java.math.BigDecimal rounded =
          exact.round(new java.math.MathContext(precision, java.math.RoundingMode.HALF_EVEN));
      if (rounded.doubleValue() == Math.abs(d)) {
        shortest = rounded;
        break;
      }
    }
    shortest = shortest.stripTrailingZeros();
    String digits = shortest.unscaledValue().toString();
    int k = digits.length();
    // The value is digits × 10^(n − k).
    int n = k - shortest.scale();
    StringBuilder out = new StringBuilder();
    if (d < 0) out.append('-');
    if (k <= n && n <= 21) {
      out.append(digits).append("0".repeat(n - k));
    } else if (0 < n && n <= 21) {
      out.append(digits, 0, n).append('.').append(digits, n, k);
    } else if (-6 < n && n <= 0) {
      out.append("0.").append("0".repeat(-n)).append(digits);
    } else {
      out.append(digits.charAt(0));
      if (k > 1) out.append('.').append(digits, 1, k);
      out.append('e').append(n - 1 >= 0 ? "+" : "-").append(Math.abs(n - 1));
    }
    return out.toString();
  }

  private static void quote(String text, StringBuilder out) {
    out.append('"');
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        default -> {
          if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          else out.append(c);
        }
      }
    }
    out.append('"');
  }

  /** [script]'s value, by value, waiting for it. */
  Object evaluateNow(String script) {
    JSONObject result =
        cdp.call(
            session, "Runtime.evaluate", json("expression", script, "returnByValue", Boolean.TRUE));
    JSONObject exception = result.optJSONObject("exceptionDetails");
    if (exception != null) throw new IllegalStateException("page script failed: " + exception);
    JSONObject value = result.optJSONObject("result");
    return value == null ? null : value.opt("value");
  }

  /** Answers the open {@code alert}/{@code confirm}/{@code prompt}. */
  void answerDialog(boolean accept, String promptText) {
    JSONObject params = json("accept", accept);
    if (promptText != null) put(params, "promptText", promptText);
    cdp.send(session, "Page.handleJavaScriptDialog", params);
  }

  /** The viewport is now [width]×[height] CSS pixels at [scale]. */
  void resize(int width, int height, double scale) {
    if (width <= 0 || height <= 0) return;
    if (width == this.width && height == this.height && scale == this.scale) return;
    this.width = width;
    this.height = height;
    this.scale = scale;
    metrics();
  }

  /**
   * {@code useWideViewPort}: on, the page lays out as Chrome on a phone does, by its viewport tag
   * or 980 CSS pixels wide without one; off, as a WebView does by default, at the view's width
   * whatever the tag says. Chromium's mobile emulation is the first, its desktop one the second;
   * a page with no viewport tag (Markor's note view) was laid out 980 pixels wide and shrunk.
   */
  void wideViewPort(boolean wide) {
    if (wide == this.wide) return;
    this.wide = wide;
    if (width > 0 && height > 0) metrics();
  }

  private void metrics() {
    cdp.call(
        session,
        "Emulation.setDeviceMetricsOverride",
        json(
            "width",
            width,
            "height",
            height,
            "deviceScaleFactor",
            scale,
            "mobile",
            wide,
            "screenWidth",
            width,
            "screenHeight",
            height));
    if (painting) startScreencast();
  }

  /** Whether the view is shown: frames come only while it is. */
  void paint(boolean on) {
    if (on == painting) return;
    painting = on;
    if (on) {
      startScreencast();
    } else {
      cdp.send(session, "Page.stopScreencast", null);
    }
  }

  private void startScreencast() {
    try {
      cdp.call(session, "Page.stopScreencast", null);
      cdp.call(session, "Page.startScreencast", screencastParams());
      screencastFailed = false;
    } catch (Cdp.CdpException e) {
      screencastFailed = true;
      throw e;
    }
  }

  /** Starts the screencast a failed start left off, without waiting: called on the events thread. */
  private void retryScreencast() {
    if (!painting || !screencastFailed) return;
    screencastFailed = false;
    cdp.send(session, "Page.startScreencast", screencastParams())
        .whenComplete((result, e) -> {
          if (e != null) screencastFailed = true;
        });
  }

  private JSONObject screencastParams() {
    return json(
            "format",
            opaque ? "jpeg" : "png",
            "quality",
            JPEG_QUALITY,
            "maxWidth",
            (int) Math.round(width * scale),
            "maxHeight",
            (int) Math.round(height * scale),
            "everyNthFrame",
            1);
  }

  /** The viewport now at the device's scale: a JPEG, or a PNG where the page lets the view show. */
  byte[] capture(long timeoutMs) {
    String data =
        cdp.call(
                session,
                "Page.captureScreenshot",
                opaque
                    ? json("format", "jpeg", "quality", JPEG_QUALITY)
                    : json("format", "png"),
                timeoutMs)
            .optString("data");
    return Base64.getDecoder().decode(data);
  }

  /** The page's size and scroll position in CSS pixels: {@code cssContentSize}, … */
  JSONObject layoutMetrics() {
    return cdp.call(session, "Page.getLayoutMetrics", null);
  }

  /**
   * A tap at ([x], [y]) CSS pixels: the mouse presses and releases there, as {@link
   * ChromiumTab#tap} does. ({@code Input.dispatchTouchEvent} right after a load sometimes lands at
   * half the point, on the wrong element.)
   */
  void tap(double x, double y) {
    mouse("mouseMoved", x, y, 0);
    mouse("mousePressed", x, y, 1);
    mouse("mouseReleased", x, y, 1);
  }

  private void mouse(String type, double x, double y, int clicks) {
    JSONObject params = json("type", type, "x", x, "y", y);
    if (clicks > 0) {
      put(params, "button", "left");
      put(params, "buttons", 1);
      put(params, "clickCount", clicks);
    }
    cdp.call(session, "Input.dispatchMouseEvent", params);
  }

  /** A mouse wheel at ([x], [y]) by ([dx], [dy]) CSS pixels. */
  void wheel(double x, double y, double dx, double dy) {
    cdp.call(
        session,
        "Input.dispatchMouseEvent",
        json("type", "mouseWheel", "x", x, "y", y, "deltaX", dx, "deltaY", dy));
  }

  void insertText(String text) {
    cdp.call(session, "Input.insertText", json("text", text));
  }

  /** A key that is not text, pressed and released. */
  void key(String key, String code, int keyCode, int modifiers) {
    JSONObject down =
        json(
            "type", "rawKeyDown",
            "key", key,
            "code", code,
            "windowsVirtualKeyCode", keyCode,
            "nativeVirtualKeyCode", keyCode,
            "modifiers", modifiers);
    if ("Enter".equals(key)) {
      put(down, "type", "keyDown");
      put(down, "text", "\r");
    }
    cdp.call(session, "Input.dispatchKeyEvent", down);
    cdp.call(
        session,
        "Input.dispatchKeyEvent",
        json(
            "type", "keyUp",
            "key", key,
            "code", code,
            "windowsVirtualKeyCode", keyCode,
            "nativeVirtualKeyCode", keyCode,
            "modifiers", modifiers));
  }

  /** An editing shortcut, as {@link ChromiumTab#command} sends it. */
  void command(String command, String key, int keyCode, int modifiers) {
    String code = "Key" + key.toUpperCase(Locale.ROOT);
    cdp.call(
        session,
        "Input.dispatchKeyEvent",
        json(
            "type", "rawKeyDown",
            "key", key,
            "code", code,
            "windowsVirtualKeyCode", keyCode,
            "modifiers", modifiers,
            "commands", new JSONArray().put(command)));
    cdp.call(
        session,
        "Input.dispatchKeyEvent",
        json(
            "type", "keyUp",
            "key", key,
            "code", code,
            "windowsVirtualKeyCode", keyCode,
            "modifiers", modifiers));
  }

  /** The page's elements in view, as {@link ChromiumTab#elements} reads them. */
  JSONArray elements() {
    Object value = evaluateNow(ChromiumTab.ELEMENTS_SCRIPT);
    if (value instanceof String text) {
      try {
        return new JSONArray(text);
      } catch (JSONException e) {
        return new JSONArray();
      }
    }
    return value instanceof JSONArray array ? array : new JSONArray();
  }

  // -------------------------------------------------------------------------------------------
  // Cookies, in the WebViews' context

  /** Every cookie of the WebViews' context ({@code Storage.getCookies}). */
  static JSONArray cookies(Chromium browser) {
    JSONArray cookies =
        browser
            .cdp
            .call("", "Storage.getCookies", json("browserContextId", context(browser)))
            .optJSONArray("cookies");
    return cookies == null ? new JSONArray() : cookies;
  }

  static void setCookies(Chromium browser, JSONArray cookies) {
    browser.cdp.call(
        "",
        "Storage.setCookies",
        json("cookies", cookies, "browserContextId", context(browser)));
  }

  /** A cookie as {@link #cookies} reads it, as {@code Storage.setCookies} takes it back. */
  static JSONObject cookieParam(JSONObject cookie) {
    JSONObject param = new JSONObject();
    // Every attribute Storage.setCookies takes back: a partitioned (CHIPS) cookie stays in its
    // partition, and its priority and source scheme and port are kept.
    for (String key : COOKIE_PARAM_KEYS) {
      if (cookie.has(key)) put(param, key, cookie.opt(key));
    }
    double expires = cookie.optDouble("expires", -1);
    if (!cookie.optBoolean("session", expires <= 0) && expires > 0) put(param, "expires", expires);
    return param;
  }

  private static final String[] COOKIE_PARAM_KEYS = {
    "name",
    "value",
    "domain",
    "path",
    "secure",
    "httpOnly",
    "sameSite",
    "priority",
    "sameParty",
    "sourceScheme",
    "sourcePort",
    "partitionKey"
  };

  /**
   * A browser's key for a cookie: its name, domain (host-only or not), path and partition, so a
   * partitioned (CHIPS) cookie and an unpartitioned one of the same name are two cookies.
   */
  static String cookieKey(JSONObject cookie) {
    String domain = cookie.optString("domain").toLowerCase(Locale.ROOT);
    if (domain.startsWith(".")) domain = domain.substring(1);
    Object partition = cookie.opt("partitionKey");
    String partitionKey;
    if (partition instanceof JSONObject site) {
      partitionKey =
          site.optString("topLevelSite") + "|" + site.optBoolean("hasCrossSiteAncestor");
    } else {
      partitionKey = partition == null || partition == JSONObject.NULL ? "" : partition.toString();
    }
    return cookie.optString("name")
        + "\n"
        + domain
        + "\n"
        + cookie.optString("path", "/")
        + "\n"
        + partitionKey;
  }

  static void clearCookies(Chromium browser) {
    browser.cdp.call("", "Storage.clearCookies", json("browserContextId", context(browser)));
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    cdp.unlisten(session, sessionListener);
    cdp.unlisten("", browserListener);
    try {
      cdp.send("", "Target.closeTarget", json("targetId", targetId));
    } catch (RuntimeException e) {
      // The browser has gone already.
    }
  }

  // -------------------------------------------------------------------------------------------
  // Events, on the receiver thread

  private void browserEvent(String method, JSONObject params) {
    if ("Target.targetInfoChanged".equals(method)) {
      JSONObject info = params.optJSONObject("targetInfo");
      if (info != null && targetId.equals(info.optString("targetId"))) {
        String committed = info.optString("url", "");
        String now = info.optString("title", "");
        if (now.equals(committed) || committed.endsWith("://" + now)) now = "";
        if (!now.isEmpty() && !now.equals(title)) {
          title = now;
          client.title(now);
        }
      }
    } else if ("Target.targetDestroyed".equals(method)
        && targetId.equals(params.optString("targetId"))
        && !closed) {
      closed = true;
      client.closed();
    }
  }

  private void event(String method, JSONObject params) {
    if (ChromiumTab.trace && !method.equals("Page.screencastFrame")) {
      String text = params.toString();
      System.err.println(
          "webview: cdp "
              + method
              + " "
              + (text.length() > 300 ? text.substring(0, 300) + "…" : text));
    }
    switch (method) {
      case "Page.screencastFrame" -> {
        cdp.send(session, "Page.screencastFrameAck", json("sessionId", params.optInt("sessionId")));
        JSONObject metadata = params.optJSONObject("metadata");
        client.frame(
            Base64.getDecoder().decode(params.optString("data")),
            metadata == null ? new JSONObject() : metadata);
      }
      case "Fetch.requestPaused" -> paused(params);
      case "Runtime.bindingCalled" -> {
        String name = params.optString("name");
        if (ExternalNavigations.BINDING.equals(name)) {
          external(params.optString("payload"), false, true, true);
        } else if (BRIDGE_BINDING.equals(name)) {
          String payload = params.optString("payload");
          bridgeTitle(payload);
          client.bridge(payload);
        } else if (TITLE_BINDING.equals(name)) {
          retitle(params.optString("payload"));
        }
      }
      case "Page.frameRequestedNavigation" ->
          external(params.optString("url"), false, isMainFrame(params.optString("frameId")), false);
      case "Page.frameStartedLoading" -> {
        if (isMainFrame(params.optString("frameId"))) client.progress(10);
      }
      case "Page.frameNavigated" -> {
        JSONObject frame = params.optJSONObject("frame");
        if (frame != null && frame.optString("parentId", "").isEmpty()) {
          mainFrame = frame.optString("id");
          retryScreencast();
          String committed = toApp(frame.optString("url") + frame.optString("urlFragment", ""));
          url = committed;
          title = "";
          expected = null;
          client.progress(30);
          String loader = frame.optString("loaderId", "");
          String original = loader.isEmpty() ? null : originals.remove(loader);
          client.pageStarted(committed, original != null ? original : committed);
          client.historyChanged(committed, false);
          // Back or forward to a page Chromium kept whole: no load event comes, but it is loaded.
          if ("BackForwardCacheRestore".equals(params.optString("type"))) {
            client.progress(100);
            finished(committed);
          }
        }
      }
      case "Page.navigatedWithinDocument" -> {
        if (isMainFrame(params.optString("frameId"))) {
          url = toApp(params.optString("url"));
          client.historyChanged(url, true);
        }
      }
      case "Page.domContentEventFired" -> client.progress(70);
      case "Page.loadEventFired" -> {
        retryScreencast();
        client.progress(100);
        finished(url);
      }
      case "Page.javascriptDialogOpening" ->
          client.dialog(
              params.optString("type"),
              params.optString("message"),
              params.optString("defaultPrompt", ""),
              params.optString("url"));
      case "Runtime.consoleAPICalled" -> console(params);
      case "Runtime.exceptionThrown" -> {
        JSONObject details = params.optJSONObject("exceptionDetails");
        if (details != null) {
          JSONObject exception = details.optJSONObject("exception");
          String text =
              exception != null && exception.has("description")
                  ? exception.optString("description")
                  : details.optString("text");
          client.console(
              "error", "Uncaught " + text, details.optString("url"), details.optInt("lineNumber") + 1);
        }
      }
      case "Network.requestWillBeSent" -> {
        JSONObject request = params.optJSONObject("request");
        if (request == null) break;
        String requestUrl = toApp(request.optString("url") + request.optString("urlFragment", ""));
        boolean main =
            "Document".equals(params.optString("type")) && isMainFrame(params.optString("frameId"));
        if (params.has("redirectResponse") && "Document".equals(params.optString("type"))) {
          external(requestUrl, true, main, false);
        }
        if (main && !params.has("redirectResponse")) {
          // A main-frame navigation's first request: the URL it was asked for, whoever asked
          // (the app, the page, history), kept by its loader until it commits.
          if (originals.size() > 100) originals.clear();
          originals.put(params.optString("requestId"), requestUrl);
        }
        if (requests.size() > 2000) requests.clear();
        requests.put(
            params.optString("requestId"),
            new Resource(
                requestUrl,
                request.optString("method", "GET"),
                request.optJSONObject("headers"),
                main,
                params.optBoolean("hasUserGesture")));
        if (!requestUrl.contains(BRIDGE_PATH)) client.loadResource(requestUrl);
        Request waiting = awaitingGesture.remove(params.optString("requestId"));
        if (waiting != null) client.request(waiting.withGesture(params.optBoolean("hasUserGesture")));
      }
      case "Network.responseReceived" -> {
        JSONObject response = params.optJSONObject("response");
        Resource resource = requests.get(params.optString("requestId"));
        if (response != null && resource != null && response.optInt("status") >= 400) {
          client.httpError(
              resource,
              response.optInt("status"),
              response.optString("statusText"),
              response.optString("mimeType"),
              response.optJSONObject("headers"));
        }
      }
      case "Network.loadingFinished" -> requests.remove(params.optString("requestId"));
      case "Network.responseReceivedExtraInfo" -> {
        if (cookiesBlocked && setsCookie(params.optJSONObject("headers"))) {
          // Refused: what the server set goes again, by the cookie jar's own thread and lock.
          client.refusedCookie();
        }
      }
      case "Network.loadingFailed" -> {
        Resource resource = requests.remove(params.optString("requestId"));
        String error = params.optString("errorText");
        // Cancelled: by the page, a new navigation, or the client's own shouldOverrideUrlLoading.
        if (resource != null && !params.optBoolean("canceled") && !error.equals("net::ERR_ABORTED")) {
          client.failed(resource, error);
        }
      }
      case "Inspector.detached", "Inspector.targetCrashed" -> {
        if (!closed) {
          closed = true;
          client.closed();
        }
      }
      default -> {}
    }
  }

  private void console(JSONObject params) {
    StringBuilder text = new StringBuilder();
    JSONArray args = params.optJSONArray("args");
    for (int i = 0; args != null && i < args.length(); i++) {
      JSONObject arg = args.optJSONObject(i);
      if (arg == null) continue;
      if (text.length() > 0) text.append(' ');
      if (arg.has("value")) {
        Object value = arg.opt("value");
        text.append(value == JSONObject.NULL ? "null" : String.valueOf(value));
      } else if (arg.has("unserializableValue")) {
        text.append(arg.optString("unserializableValue"));
      } else {
        text.append(arg.optString("description", arg.optString("type")));
      }
    }
    String source = "";
    int line = 0;
    JSONObject stack = params.optJSONObject("stackTrace");
    JSONArray frames = stack == null ? null : stack.optJSONArray("callFrames");
    if (frames != null && frames.length() > 0) {
      JSONObject top = frames.optJSONObject(0);
      source = top.optString("url");
      line = top.optInt("lineNumber") + 1;
    }
    String type = params.optString("type", "log");
    String level =
        switch (type) {
          case "error", "assert" -> "error";
          case "warning" -> "warning";
          case "debug" -> "debug";
          case "info" -> "log";
          default -> "log";
        };
    client.console(level, text.toString(), source, line);
  }

  private static boolean setsCookie(JSONObject headers) {
    if (headers == null) return false;
    Iterator<String> names = headers.keys();
    while (names.hasNext()) {
      if ("set-cookie".equalsIgnoreCase(names.next())) return true;
    }
    return false;
  }

  private boolean isMainFrame(String frameId) {
    return mainFrame == null || mainFrame.equals(frameId);
  }

  private String lastExternal;

  /** [target] goes to the client once, however many of Chromium's events report it. */
  private void external(String target, boolean redirect, boolean main, boolean guarded) {
    if (target == null || target.isEmpty() || WebSchemes.isWeb(target)) return;
    if (target.startsWith("file:")) return;
    if (!guarded && target.equals(lastExternal)) {
      lastExternal = null;
      return;
    }
    if (guarded) lastExternal = target;
    client.external(target, redirect, main);
  }

  private void paused(JSONObject params) {
    String requestId = params.optString("requestId");
    JSONObject request = params.optJSONObject("request");
    String requestUrl =
        request == null
            ? ""
            : toApp(request.optString("url") + request.optString("urlFragment", ""));
    String type = params.optString("resourceType");
    boolean responseStage = params.has("responseStatusCode") || params.has("responseErrorReason");
    if (responseStage) {
      int status = params.optInt("responseStatusCode", 0);
      String location = null;
      if (status >= 300 && status < 400) {
        JSONArray headers = params.optJSONArray("responseHeaders");
        for (int i = 0; headers != null && i < headers.length(); i++) {
          JSONObject header = headers.optJSONObject(i);
          if (header != null && "location".equalsIgnoreCase(header.optString("name"))) {
            location = header.optString("value");
          }
        }
      }
      if (location != null && !WebSchemes.isWeb(location) && !location.startsWith("file:")) {
        cdp.send(
            session, "Fetch.failRequest", json("requestId", requestId, "errorReason", "Aborted"));
        external(location, true, isMainFrame(params.optString("frameId")), true);
      } else {
        cdp.send(session, "Fetch.continueRequest", json("requestId", requestId));
      }
      return;
    }
    boolean main = "Document".equals(type) && isMainFrame(params.optString("frameId"));
    boolean redirect = params.has("redirectedRequestId");
    JSONObject headers = request == null ? null : request.optJSONObject("headers");
    String method = request == null ? "GET" : request.optString("method", "GET");
    Resource resource = new Resource(requestUrl, method, headers, main, false);
    String postData = request == null ? null : request.optString("postData", null);
    Kind kind;
    Load load = null;
    if (requestUrl.contains(BRIDGE_PATH)) {
      kind = Kind.BRIDGE;
    } else if (main && !redirect && expected != null) {
      kind = Kind.LOAD;
      load = expected;
      expected = null;
    } else if (main && !"POST".equalsIgnoreCase(method)) {
      kind = Kind.NAVIGATION;
    } else {
      kind = Kind.RESOURCE;
    }
    Request paused = new Request(requestId, kind, resource, redirect, type, postData, load);
    if (kind == Kind.BRIDGE) bridgeTitle(postData);
    if (kind != Kind.NAVIGATION) {
      client.request(paused);
      return;
    }
    // Whether a person's gesture started it is Network.requestWillBeSent's, which may come before
    // or after this: the request goes to the client once both are known, or after a moment
    // without it, never by waiting here.
    String networkId = params.optString("networkId", "");
    Resource seen = networkId.isEmpty() ? null : requests.get(networkId);
    if (seen != null || networkId.isEmpty()) {
      client.request(paused.withGesture(seen != null && seen.hasGesture));
      return;
    }
    awaitingGesture.put(networkId, paused);
    GESTURE_WAIT.schedule(
        () -> {
          Request late = awaitingGesture.remove(networkId);
          if (late != null) client.request(late.withGesture(false));
        },
        GESTURE_WAIT_MS,
        java.util.concurrent.TimeUnit.MILLISECONDS);
  }

  /** How long a paused navigation waits for its {@code Network.requestWillBeSent}. */
  private static final long GESTURE_WAIT_MS = 500;

  private static final java.util.concurrent.ScheduledExecutorService GESTURE_WAIT =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread thread = new Thread(r, "webview-gesture-wait");
            thread.setDaemon(true);
            return thread;
          });

  /** Paused navigations whose {@code Network.requestWillBeSent} has not come yet, by its id. */
  private final Map<String, Request> awaitingGesture =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** [now] is the page's title: the client hears of it if it changed. */
  private void retitle(String now) {
    if (now != null && !now.isEmpty() && !now.equals(title)) {
      title = now;
      client.title(now);
    }
  }

  /**
   * A Java bridge call carries the page's title ({@code t}) as it was when the page made the call,
   * so the app's method sees the title the page had set by then: Hotwire Native reads {@code
   * getTitle()} for its toolbar from its visit-completed callback, before {@link #TITLE_SCRIPT}'s
   * observer has run.
   */
  private void bridgeTitle(String payload) {
    if (payload == null || payload.isEmpty()) return;
    try {
      retitle(new JSONObject(payload).optString("t", ""));
    } catch (org.json.JSONException e) {
      // Not a bridge message: nothing to note.
    }
  }

  /**
   * The main frame's document at [finishedUrl] has loaded: its title is read first, so the page's
   * title is the new document's by the time {@link Client#pageFinished} is heard, as a device's
   * WebView has it by {@code onPageFinished} ({@code Target.targetInfoChanged} can come later).
   * Sent without waiting, as on the events thread.
   */
  private void finished(String finishedUrl) {
    cdp.send(session, "Runtime.evaluate", json("expression", "document.title"))
        .whenComplete(
            (result, error) -> {
              JSONObject value = result == null ? null : result.optJSONObject("result");
              String now = value == null ? "" : value.optString("value", "");
              if (!now.isEmpty() && !now.equals(title)) {
                title = now;
                client.title(now);
              }
              client.pageFinished(finishedUrl);
            });
  }

  /** {@code name=value; …} cookies of [all] that [target] would be sent. */
  static String cookieHeader(JSONArray all, String target, long nowSeconds) {
    java.net.URI uri;
    try {
      uri = java.net.URI.create(target);
    } catch (IllegalArgumentException e) {
      return null;
    }
    String host = uri.getHost();
    if (host == null) return null;
    host = host.toLowerCase(Locale.ROOT);
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    boolean secure = "https".equalsIgnoreCase(uri.getScheme());
    List<String> pairs = new ArrayList<>();
    for (int i = 0; i < all.length(); i++) {
      JSONObject cookie = all.optJSONObject(i);
      if (cookie == null) continue;
      String domain = cookie.optString("domain").toLowerCase(Locale.ROOT);
      boolean hostOnly = !domain.startsWith(".");
      String bare = hostOnly ? domain : domain.substring(1);
      boolean domainMatches =
          hostOnly ? host.equals(bare) : host.equals(bare) || host.endsWith("." + bare);
      if (!domainMatches) continue;
      String cookiePath = cookie.optString("path", "/");
      if (!(path.equals(cookiePath)
          || (path.startsWith(cookiePath)
              && (cookiePath.endsWith("/") || path.charAt(cookiePath.length()) == '/')))) {
        continue;
      }
      if (cookie.optBoolean("secure") && !secure && !"localhost".equals(host)) continue;
      double expires = cookie.optDouble("expires", -1);
      if (!cookie.optBoolean("session", expires <= 0) && expires > 0 && expires < nowSeconds) {
        continue;
      }
      pairs.add(cookie.optString("name") + "=" + cookie.optString("value"));
    }
    return pairs.isEmpty() ? null : String.join("; ", pairs);
  }

  /** {@code Set-Cookie} [value] for [target] as a {@code Storage.setCookies} cookie. */
  static JSONObject cookieParam(String target, String value, long nowSeconds) {
    String[] parts = value.split(";");
    String pair = parts[0].trim();
    int equals = pair.indexOf('=');
    JSONObject cookie =
        json(
            "name",
            equals < 0 ? "" : pair.substring(0, equals).trim(),
            "value",
            equals < 0 ? pair : pair.substring(equals + 1).trim());
    java.net.URI uri = java.net.URI.create(target);
    String host = uri.getHost() == null ? "" : uri.getHost();
    put(cookie, "domain", host);
    String defaultPath = uri.getRawPath();
    if (defaultPath == null || defaultPath.isEmpty() || !defaultPath.startsWith("/")) {
      defaultPath = "/";
    } else {
      int slash = defaultPath.lastIndexOf('/');
      defaultPath = slash <= 0 ? "/" : defaultPath.substring(0, slash);
    }
    put(cookie, "path", defaultPath);
    for (int i = 1; i < parts.length; i++) {
      String attribute = parts[i].trim();
      int eq = attribute.indexOf('=');
      String name = (eq < 0 ? attribute : attribute.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
      String attributeValue = eq < 0 ? "" : attribute.substring(eq + 1).trim();
      switch (name) {
        case "domain" -> {
          if (!attributeValue.isEmpty()) {
            put(
                cookie,
                "domain",
                "." + (attributeValue.startsWith(".") ? attributeValue.substring(1) : attributeValue));
          }
        }
        case "path" -> {
          if (attributeValue.startsWith("/")) put(cookie, "path", attributeValue);
        }
        case "secure" -> put(cookie, "secure", Boolean.TRUE);
        case "httponly" -> put(cookie, "httpOnly", Boolean.TRUE);
        case "samesite" -> {
          String same = attributeValue.toLowerCase(Locale.ROOT);
          put(
              cookie,
              "sameSite",
              same.equals("strict") ? "Strict" : same.equals("none") ? "None" : "Lax");
        }
        case "max-age" -> {
          try {
            put(cookie, "expires", (double) (nowSeconds + Long.parseLong(attributeValue)));
          } catch (NumberFormatException e) {
            // Ignored, as a browser ignores it.
          }
        }
        case "expires" -> {
          if (!cookie.has("expires")) {
            try {
              long at =
                  java.time.ZonedDateTime.parse(
                          attributeValue, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                      .toEpochSecond();
              put(cookie, "expires", (double) at);
            } catch (RuntimeException e) {
              // Unparseable: a session cookie.
            }
          }
        }
        default -> {}
      }
    }
    return cookie;
  }

  static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static void put(JSONObject object, String key, Object value) {
    try {
      object.put(key, value);
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }

  @Override
  public String toString() {
    return String.format(Locale.ROOT, "WebViewTab(%s, %dx%d@%.2f)", url, width, height, scale);
  }
}
