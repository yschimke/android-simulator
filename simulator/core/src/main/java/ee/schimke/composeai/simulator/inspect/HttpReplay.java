package ee.schimke.composeai.simulator.inspect;

import ee.schimke.composeai.simulator.Protocol;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Network replay (HAR 1.2) and per-route fault injection / mock rules for the simulator's OkHttp 5
 * hook.
 *
 * <p>Kept free of any {@code okhttp3} reference so loading it from {@link HttpInspector} or {@link
 * ee.schimke.composeai.simulator.NetworkSim} never links OkHttp in an app that does not ship it;
 * {@link OkHttpReplay} translates {@link Decision}s into real {@code okhttp3.Response}s or {@code
 * IOException}s.
 */
public final class HttpReplay {

  /** Path to a HAR 1.2 file to replay from launch ({@code --network-replay}). */
  public static final String REPLAY_PROPERTY = "composeai.simulator.networkReplay";

  /** What an unmatched request does in replay mode: {@code fail} (default), {@code pass}, {@code error}. */
  public static final String MISS_PROPERTY = "composeai.simulator.networkReplayMiss";

  /** What happens when HAR replay is active and a request matches no rule and no HAR entry. */
  public enum MissPolicy {
    /** Throw an {@link IOException} and report an {@code error} event. */
    FAIL,
    /** Pass the request through to the real network quietly. */
    PASS,
    /** Report an {@code error} event and pass the request through to the real network. */
    ERROR;

    public static MissPolicy parse(String value) {
      if (value == null) return FAIL;
      switch (value.trim().toLowerCase(Locale.ROOT)) {
        case "fail":
          return FAIL;
        case "pass":
          return PASS;
        case "error":
          return ERROR;
        default:
          throw new IllegalArgumentException(
              "unknown network replay miss policy '" + value + "' (expected fail, pass or error)");
      }
    }

    public String id() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** Fault kinds for {@code fail} route rules. */
  public enum FaultKind {
    CONNECTION_RESET,
    TIMEOUT,
    DNS_ERROR,
    EOF,
    TLS_ERROR,
    IO_ERROR;

    public static FaultKind parse(String raw) {
      if (raw == null || raw.isBlank()) return IO_ERROR;
      switch (raw.trim().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "")) {
        case "connectionreset":
        case "reset":
          return CONNECTION_RESET;
        case "timeout":
        case "sockettimeout":
          return TIMEOUT;
        case "dnserror":
        case "dns":
        case "unknownhost":
          return DNS_ERROR;
        case "eof":
        case "unexpectedeof":
          return EOF;
        case "tlserror":
        case "tls":
        case "ssl":
        case "sslhandshake":
          return TLS_ERROR;
        default:
          return IO_ERROR;
      }
    }
  }

  /** What {@link OkHttpReplay} should do for one intercepted request. */
  public sealed interface Decision {
    /** Let the request proceed to the real network. */
    record Pass() implements Decision {}

    /** Return a synthetic HTTP response without opening a socket. */
    record Respond(
        int status,
        String statusText,
        String protocol,
        List<HttpExchange.Header> headers,
        String contentType,
        byte[] body,
        long delayMs)
        implements Decision {}

    /** Throw an {@link IOException} without opening a socket. */
    record Fail(FaultKind kind, String message, long delayMs) implements Decision {}

    /** Unmatched request under HAR replay. */
    record Miss(boolean fail, boolean reportError, String message) implements Decision {}
  }

  private static final Decision PASS = new Decision.Pass();

  private static final Object lock = new Object();
  private static HarStore harStore;
  private static MissPolicy missPolicy = MissPolicy.FAIL;
  private static Set<String> ignoreQueryParams = Collections.emptySet();
  private static boolean matchBody;
  private static final List<RouteRule> routes = new ArrayList<>();
  private static long replayHits;
  private static long replayMisses;
  private static volatile Consumer<String> missListener;

  private HttpReplay() {}

  /** Installs launch-time replay from {@link #REPLAY_PROPERTY} and {@link #MISS_PROPERTY}. */
  public static void installFromProperties() {
    String miss = System.getProperty(MISS_PROPERTY);
    if (miss != null && !miss.isBlank()) {
      setMissPolicy(MissPolicy.parse(miss));
    }
    String harPath = System.getProperty(REPLAY_PROPERTY);
    if (harPath != null && !harPath.isBlank()) {
      try {
        loadHar(new File(harPath));
      } catch (IOException | JSONException e) {
        throw new IllegalStateException(
            "cannot load --network-replay " + harPath + ": " + e.getMessage(), e);
      }
    }
  }

  /** Listener called with a message whenever a HAR replay miss should emit an {@code error} event. */
  public static void setMissListener(Consumer<String> listener) {
    missListener = listener;
  }

  /** Whether any HAR replay or per-route rule is currently active. */
  public static boolean active() {
    synchronized (lock) {
      return harStore != null || !routes.isEmpty();
    }
  }

  /** Loads a HAR 1.2 file for replay. */
  public static void loadHar(File file) throws IOException, JSONException {
    if (!file.isFile()) {
      throw new IOException("no such HAR file: " + file.getPath());
    }
    String text = Files.readString(file.toPath(), StandardCharsets.UTF_8);
    loadHar(new JSONObject(text), file.getPath());
  }

  /** Loads a HAR 1.2 JSON document for replay. */
  public static void loadHar(JSONObject root, String source) throws JSONException {
    HarStore parsed = HarStore.parse(root, source);
    synchronized (lock) {
      harStore = parsed;
      replayHits = 0;
      replayMisses = 0;
    }
  }

  /** Stops HAR replay. */
  public static void clearHar() {
    synchronized (lock) {
      harStore = null;
      replayHits = 0;
      replayMisses = 0;
    }
  }

  /** Resets HAR sequence cursors and hit/miss counters. */
  public static void resetHarCursors() {
    synchronized (lock) {
      if (harStore != null) harStore.resetCursors();
      replayHits = 0;
      replayMisses = 0;
    }
  }

  public static void setMissPolicy(MissPolicy policy) {
    synchronized (lock) {
      missPolicy = policy == null ? MissPolicy.FAIL : policy;
    }
  }

  public static void setIgnoreQueryParams(Set<String> params) {
    synchronized (lock) {
      ignoreQueryParams =
          params == null || params.isEmpty()
              ? Collections.emptySet()
              : Collections.unmodifiableSet(new LinkedHashSet<>(params));
    }
  }

  public static void setMatchBody(boolean require) {
    synchronized (lock) {
      matchBody = require;
    }
  }

  /** Replaces all per-route rules. */
  public static void setRoutes(List<RouteRule> newRoutes) {
    synchronized (lock) {
      routes.clear();
      if (newRoutes != null) routes.addAll(newRoutes);
    }
  }

  /** Appends one per-route rule. */
  public static void addRoute(RouteRule rule) {
    synchronized (lock) {
      routes.add(rule);
    }
  }

  /** Clears all per-route rules. */
  public static void clearRoutes() {
    synchronized (lock) {
      routes.clear();
    }
  }

  /** Clears both HAR replay and per-route rules (for tests). */
  public static void reset() {
    synchronized (lock) {
      harStore = null;
      missPolicy = MissPolicy.FAIL;
      ignoreQueryParams = Collections.emptySet();
      matchBody = false;
      routes.clear();
      replayHits = 0;
      replayMisses = 0;
    }
  }

  /**
   * Applies any replay or route fields present in [c] (shared by the {@code http} and {@code
   * network} commands). Returns true if at least one replay/route field was handled.
   */
  public static boolean applyCommand(JSONObject c) throws IOException, JSONException {
    boolean handled = false;
    if (c.has("replayMiss")) {
      setMissPolicy(MissPolicy.parse(c.getString("replayMiss")));
      handled = true;
    }
    if (c.has("ignoreQueryParams")) {
      setIgnoreQueryParams(parseStringSet(c.getJSONArray("ignoreQueryParams")));
      handled = true;
    }
    if (c.has("matchBody")) {
      setMatchBody(c.getBoolean("matchBody"));
      handled = true;
    }
    if (c.has("replay")) {
      Object replayVal = c.get("replay");
      if (replayVal == JSONObject.NULL
          || Boolean.FALSE.equals(replayVal)
          || (replayVal instanceof String s && s.isBlank())) {
        clearHar();
      } else if (replayVal instanceof String path) {
        loadHar(new File(path));
      } else if (replayVal instanceof JSONObject obj) {
        if (obj.has("miss")) setMissPolicy(MissPolicy.parse(obj.getString("miss")));
        if (obj.has("ignoreQueryParams")) {
          setIgnoreQueryParams(parseStringSet(obj.getJSONArray("ignoreQueryParams")));
        }
        if (obj.has("matchBody")) setMatchBody(obj.getBoolean("matchBody"));
        if (obj.has("har")) {
          Object harVal = obj.get("har");
          if (harVal == JSONObject.NULL || (harVal instanceof String s && s.isBlank())) {
            clearHar();
          } else {
            loadHar(new File(obj.getString("har")));
          }
        }
      } else {
        throw new IllegalArgumentException(
            "replay must be a HAR path, an object {har, miss?, ignoreQueryParams?, matchBody?}, "
                + "false, or null");
      }
      handled = true;
    }
    if (c.optBoolean("resetReplay", false)) {
      resetHarCursors();
      handled = true;
    }
    if (c.optBoolean("clearRoutes", false)) {
      clearRoutes();
      handled = true;
    }
    if (c.has("routes")) {
      Object routesVal = c.get("routes");
      if (routesVal == JSONObject.NULL) {
        clearRoutes();
      } else if (routesVal instanceof JSONArray array) {
        List<RouteRule> parsed = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
          parsed.add(RouteRule.parse(array.getJSONObject(i)));
        }
        setRoutes(parsed);
      } else {
        throw new IllegalArgumentException("routes must be a list of route rule objects or null");
      }
      handled = true;
    }
    if (c.has("addRoute")) {
      addRoute(RouteRule.parse(c.getJSONObject("addRoute")));
      handled = true;
    }
    return handled;
  }

  /** Status summary for {@link HttpInspector#status()} and {@code network} replies. */
  public static JSONObject replayStatus() {
    synchronized (lock) {
      if (harStore == null) return null;
      JSONArray ignored = new JSONArray();
      for (String p : ignoreQueryParams) ignored.put(p);
      return new Protocol.Json()
          .put("har", harStore.source)
          .put("entries", harStore.entries.size())
          .put("miss", missPolicy.id())
          .put("matchBody", matchBody)
          .put("ignoreQueryParams", ignored)
          .put("hits", replayHits)
          .put("misses", replayMisses)
          .object();
    }
  }

  public static int routeCount() {
    synchronized (lock) {
      return routes.size();
    }
  }

  /** Decides how to handle one request; never sleeps under the lock. */
  public static Decision decide(
      String method,
      String url,
      String host,
      String path,
      List<HttpExchange.Header> requestHeaders,
      byte[] requestBody) {
    Decision decision;
    synchronized (lock) {
      // 1. Per-route rules take precedence over HAR replay.
      for (RouteRule rule : routes) {
        if (rule.matches(method, url, host, path, requestHeaders, requestBody)) {
          return rule.toDecision();
        }
      }
      // 2. HAR replay.
      if (harStore == null) return PASS;
      HarEntry match =
          harStore.match(method, url, requestBody, ignoreQueryParams, matchBody);
      if (match != null) {
        replayHits++;
        return match.toDecision();
      }
      replayMisses++;
      String message = "network replay miss: " + method + " " + url;
      switch (missPolicy) {
        case FAIL:
          decision = new Decision.Miss(true, true, message);
          break;
        case ERROR:
          decision = new Decision.Miss(false, true, message);
          break;
        case PASS:
        default:
          decision = new Decision.Miss(false, false, null);
          break;
      }
    }
    if (decision instanceof Decision.Miss miss && miss.reportError()) {
      Consumer<String> listener = missListener;
      if (listener != null) listener.accept(miss.message());
    }
    return decision;
  }

  /** Notifies the miss listener when a miss occurs (exposed for tests). */
  static void reportMiss(String message) {
    Consumer<String> listener = missListener;
    if (listener != null) listener.accept(message);
  }

  private static Set<String> parseStringSet(JSONArray array) throws JSONException {
    Set<String> set = new LinkedHashSet<>();
    for (int i = 0; i < array.length(); i++) {
      String s = array.getString(i).trim();
      if (!s.isEmpty()) set.add(s);
    }
    return set;
  }

  // ---------------------------------------------------------------------------------------------
  // Glob matching & URL normalization

  /** Simple glob matcher: {@code *} matches any characters (including {@code /}), {@code ?} one. */
  static boolean globMatches(String pattern, String text, boolean ignoreCase) {
    if (pattern == null) return true;
    if (text == null) return false;
    String p = ignoreCase ? pattern.toLowerCase(Locale.ROOT) : pattern;
    String t = ignoreCase ? text.toLowerCase(Locale.ROOT) : text;
    int pi = 0;
    int ti = 0;
    int starIdx = -1;
    int matchIdx = 0;
    while (ti < t.length()) {
      if (pi < p.length() && (p.charAt(pi) == '?' || p.charAt(pi) == t.charAt(ti))) {
        pi++;
        ti++;
      } else if (pi < p.length() && p.charAt(pi) == '*') {
        starIdx = pi++;
        matchIdx = ti;
      } else if (starIdx != -1) {
        pi = starIdx + 1;
        ti = ++matchIdx;
      } else {
        return false;
      }
    }
    while (pi < p.length() && p.charAt(pi) == '*') pi++;
    return pi == p.length();
  }

  /**
   * Canonical URL key for HAR matching: strips fragments, filters out ignored query parameters, and
   * sorts remaining query parameters so parameter order does not cause false misses.
   */
  static String normalizeUrl(String url, Set<String> ignoredParams) {
    int hash = url.indexOf('#');
    String withoutFragment = hash >= 0 ? url.substring(0, hash) : url;
    int q = withoutFragment.indexOf('?');
    if (q < 0) return withoutFragment;
    String base = withoutFragment.substring(0, q);
    String rawQuery = withoutFragment.substring(q + 1);
    if (rawQuery.isEmpty()) return base;
    List<String[]> pairs = new ArrayList<>();
    for (String part : rawQuery.split("&")) {
      if (part.isEmpty()) continue;
      int eq = part.indexOf('=');
      String rawName = eq < 0 ? part : part.substring(0, eq);
      String rawVal = eq < 0 ? "" : part.substring(eq + 1);
      String decodedName = urlDecode(rawName);
      if (isIgnoredParam(decodedName, ignoredParams)) continue;
      pairs.add(new String[] {decodedName, urlDecode(rawVal)});
    }
    if (pairs.isEmpty()) return base;
    pairs.sort(
        Comparator.comparing((String[] a) -> a[0]).thenComparing((String[] a) -> a[1]));
    StringBuilder sb = new StringBuilder(base).append('?');
    for (int i = 0; i < pairs.size(); i++) {
      if (i > 0) sb.append('&');
      sb.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
    }
    return sb.toString();
  }

  private static boolean isIgnoredParam(String name, Set<String> ignored) {
    if (ignored == null || ignored.isEmpty()) return false;
    for (String pattern : ignored) {
      if (globMatches(pattern, name, false)) return true;
    }
    return false;
  }

  private static String urlDecode(String s) {
    try {
      return URLDecoder.decode(s, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return s;
    }
  }

  static String defaultStatusText(int status) {
    switch (status) {
      case 200:
        return "OK";
      case 201:
        return "Created";
      case 202:
        return "Accepted";
      case 204:
        return "No Content";
      case 301:
        return "Moved Permanently";
      case 302:
        return "Found";
      case 304:
        return "Not Modified";
      case 400:
        return "Bad Request";
      case 401:
        return "Unauthorized";
      case 403:
        return "Forbidden";
      case 404:
        return "Not Found";
      case 408:
        return "Request Timeout";
      case 409:
        return "Conflict";
      case 429:
        return "Too Many Requests";
      case 500:
        return "Internal Server Error";
      case 502:
        return "Bad Gateway";
      case 503:
        return "Service Unavailable";
      case 504:
        return "Gateway Timeout";
      default:
        return "";
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Per-route rules

  /** One per-route rule: matcher + synthetic response or fault. */
  public static final class RouteRule {
    final String method;
    final String urlPattern;
    final String hostPattern;
    final String pathPattern;
    final String bodyContains;
    final Map<String, String> headerPatterns;
    final int maxTimes; // <= 0 means unlimited
    final AtomicInteger used = new AtomicInteger();

    // Response fields (non-null when respond rule)
    final Decision.Respond respond;
    // Fault fields (non-null when fail rule)
    final Decision.Fail fail;

    RouteRule(
        String method,
        String urlPattern,
        String hostPattern,
        String pathPattern,
        String bodyContains,
        Map<String, String> headerPatterns,
        int maxTimes,
        Decision.Respond respond,
        Decision.Fail fail) {
      this.method = method;
      this.urlPattern = urlPattern;
      this.hostPattern = hostPattern;
      this.pathPattern = pathPattern;
      this.bodyContains = bodyContains;
      this.headerPatterns = headerPatterns;
      this.maxTimes = maxTimes;
      this.respond = respond;
      this.fail = fail;
    }

    boolean matches(
        String reqMethod,
        String reqUrl,
        String reqHost,
        String reqPath,
        List<HttpExchange.Header> reqHeaders,
        byte[] reqBody) {
      if (maxTimes > 0 && used.get() >= maxTimes) return false;
      if (method != null && !method.equals("*") && !method.equalsIgnoreCase(reqMethod)) {
        return false;
      }
      if (urlPattern != null && !globMatches(urlPattern, reqUrl, false)) return false;
      if (hostPattern != null && !globMatches(hostPattern, reqHost, true)) return false;
      if (pathPattern != null && !globMatches(pathPattern, reqPath, false)) return false;
      if (bodyContains != null) {
        if (reqBody == null) return false;
        String text = new String(reqBody, StandardCharsets.UTF_8);
        if (!text.contains(bodyContains)) return false;
      }
      if (!headerPatterns.isEmpty()) {
        for (Map.Entry<String, String> expected : headerPatterns.entrySet()) {
          boolean found = false;
          for (HttpExchange.Header h : reqHeaders) {
            if (h.name().equalsIgnoreCase(expected.getKey())
                && globMatches(expected.getValue(), h.value(), false)) {
              found = true;
              break;
            }
          }
          if (!found) return false;
        }
      }
      used.incrementAndGet();
      return true;
    }

    Decision toDecision() {
      return fail != null ? fail : respond;
    }

    public static RouteRule parse(JSONObject obj) throws IOException, JSONException {
      JSONObject match = obj.optJSONObject("match");
      String method = null;
      String url = null;
      String host = null;
      String path = null;
      String bodyContains = null;
      Map<String, String> headerPatterns = Collections.emptyMap();
      int times = obj.optInt("times", 0);
      if (match != null) {
        method = optNonBlank(match, "method");
        url = optNonBlank(match, "url");
        host = optNonBlank(match, "host");
        path = optNonBlank(match, "path");
        bodyContains = match.has("bodyContains") ? match.optString("bodyContains", null) : null;
        if (match.has("times")) times = match.getInt("times");
        JSONObject headersObj = match.optJSONObject("headers");
        if (headersObj != null && headersObj.length() > 0) {
          headerPatterns = new LinkedHashMap<>();
          Iterator<String> it = headersObj.keys();
          while (it.hasNext()) {
            String k = it.next();
            headerPatterns.put(k, headersObj.getString(k));
          }
        }
      }
      long topDelay = obj.optLong("delayMs", 0L);

      boolean hasFail = obj.has("fail") && !obj.isNull("fail");
      boolean hasRespond = obj.has("respond") && !obj.isNull("respond");
      if (hasFail == hasRespond) {
        throw new IllegalArgumentException(
            "route rule must specify exactly one of 'respond' or 'fail'");
      }

      if (hasFail) {
        Object failVal = obj.get("fail");
        FaultKind kind;
        String message;
        long delayMs = topDelay;
        if (failVal instanceof String s) {
          kind = FaultKind.parse(s);
          message = defaultFaultMessage(kind, s);
        } else if (failVal instanceof JSONObject fObj) {
          String kindStr = optNonBlank(fObj, "kind");
          if (kindStr == null) kindStr = optNonBlank(fObj, "type");
          kind = FaultKind.parse(kindStr);
          message =
              optNonBlank(fObj, "message") != null
                  ? fObj.getString("message")
                  : defaultFaultMessage(kind, kindStr);
          if (fObj.has("delayMs")) delayMs = fObj.getLong("delayMs");
        } else {
          throw new IllegalArgumentException("route rule 'fail' must be a string or object");
        }
        return new RouteRule(
            method,
            url,
            host,
            path,
            bodyContains,
            headerPatterns,
            times,
            null,
            new Decision.Fail(kind, message, Math.max(0L, delayMs)));
      }

      JSONObject resp = obj.getJSONObject("respond");
      int status = resp.optInt("status", 200);
      String statusText =
          resp.has("statusText") && !resp.isNull("statusText")
              ? resp.getString("statusText")
              : defaultStatusText(status);
      long delayMs = resp.has("delayMs") ? resp.getLong("delayMs") : topDelay;
      List<HttpExchange.Header> headers = parseHeaders(resp.opt("headers"));
      String contentType = optNonBlank(resp, "contentType");
      if (contentType == null) {
        for (HttpExchange.Header h : headers) {
          if (h.name().equalsIgnoreCase("Content-Type")) {
            contentType = h.value();
            break;
          }
        }
      }
      byte[] body;
      if (resp.has("bodyFile") && !resp.isNull("bodyFile")) {
        File f = new File(resp.getString("bodyFile"));
        if (!f.isFile()) {
          throw new IOException("route rule bodyFile not found: " + f.getPath());
        }
        body = Files.readAllBytes(f.toPath());
        if (contentType == null) contentType = guessContentType(f.getName());
      } else if (resp.has("bodyBase64") && !resp.isNull("bodyBase64")) {
        body = Base64.getDecoder().decode(resp.getString("bodyBase64"));
        if (contentType == null) contentType = "application/octet-stream";
      } else if (resp.has("body") && !resp.isNull("body")) {
        Object bodyVal = resp.get("body");
        if (bodyVal instanceof String s) {
          body = s.getBytes(StandardCharsets.UTF_8);
          if (contentType == null) {
            String trimmed = s.trim();
            contentType =
                (trimmed.startsWith("{") || trimmed.startsWith("["))
                    ? "application/json; charset=utf-8"
                    : "text/plain; charset=utf-8";
          }
        } else {
          // JSONObject or JSONArray written directly in YAML/JSON
          body = bodyVal.toString().getBytes(StandardCharsets.UTF_8);
          if (contentType == null) contentType = "application/json; charset=utf-8";
        }
      } else {
        body = new byte[0];
      }
      return new RouteRule(
          method,
          url,
          host,
          path,
          bodyContains,
          headerPatterns,
          times,
          new Decision.Respond(
              status, statusText, "http/1.1", headers, contentType, body, Math.max(0L, delayMs)),
          null);
    }

    private static String defaultFaultMessage(FaultKind kind, String raw) {
      switch (kind) {
        case CONNECTION_RESET:
          return "Connection reset";
        case TIMEOUT:
          return "timeout";
        case DNS_ERROR:
          return "Unable to resolve host";
        case EOF:
          return "unexpected end of stream";
        case TLS_ERROR:
          return "SSL handshake failed";
        case IO_ERROR:
        default:
          return raw != null && !raw.isBlank() ? raw : "injected network failure";
      }
    }

    private static List<HttpExchange.Header> parseHeaders(Object raw) throws JSONException {
      if (raw == null || raw == JSONObject.NULL) return Collections.emptyList();
      List<HttpExchange.Header> list = new ArrayList<>();
      if (raw instanceof JSONObject obj) {
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
          String k = keys.next();
          list.add(new HttpExchange.Header(k, obj.getString(k)));
        }
      } else if (raw instanceof JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) {
          JSONObject h = arr.getJSONObject(i);
          list.add(new HttpExchange.Header(h.getString("name"), h.getString("value")));
        }
      } else {
        throw new IllegalArgumentException("headers must be an object or array of {name, value}");
      }
      return list;
    }

    private static String guessContentType(String name) {
      String lower = name.toLowerCase(Locale.ROOT);
      if (lower.endsWith(".json")) return "application/json; charset=utf-8";
      if (lower.endsWith(".xml")) return "application/xml; charset=utf-8";
      if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html; charset=utf-8";
      if (lower.endsWith(".txt")) return "text/plain; charset=utf-8";
      if (lower.endsWith(".png")) return "image/png";
      if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
      if (lower.endsWith(".webp")) return "image/webp";
      return "application/octet-stream";
    }

    private static String optNonBlank(JSONObject obj, String key) {
      if (!obj.has(key) || obj.isNull(key)) return null;
      String s = obj.optString(key, null);
      return s == null || s.isBlank() ? null : s;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // HAR 1.2 store

  private static final class HarStore {
    final String source;
    final List<HarEntry> entries;
    final Map<String, Integer> cursors = new HashMap<>();

    HarStore(String source, List<HarEntry> entries) {
      this.source = source;
      this.entries = entries;
    }

    void resetCursors() {
      cursors.clear();
    }

    HarEntry match(
        String method,
        String url,
        byte[] requestBody,
        Set<String> ignoredParams,
        boolean requireBody) {
      String targetMethod = method.toUpperCase(Locale.ROOT);
      String targetUrl = normalizeUrl(url, ignoredParams);
      List<HarEntry> urlMatches = new ArrayList<>();
      for (HarEntry entry : entries) {
        if (entry.method.equals(targetMethod)
            && normalizeUrl(entry.url, ignoredParams).equals(targetUrl)) {
          urlMatches.add(entry);
        }
      }
      if (urlMatches.isEmpty()) return null;

      // Filter by request body when required or when multiple entries have distinct bodies.
      List<HarEntry> bodyMatches = new ArrayList<>();
      for (HarEntry entry : urlMatches) {
        if (bodiesEqual(entry.requestBody, requestBody)) {
          bodyMatches.add(entry);
        }
      }
      List<HarEntry> candidates;
      String bucketKey;
      if (!bodyMatches.isEmpty()) {
        candidates = bodyMatches;
        bucketKey = targetMethod + " " + targetUrl + " #" + bodyHash(requestBody);
      } else if (requireBody || hasDistinctBodies(urlMatches)) {
        return null;
      } else {
        candidates = urlMatches;
        bucketKey = targetMethod + " " + targetUrl;
      }

      int idx = cursors.getOrDefault(bucketKey, 0);
      HarEntry chosen = candidates.get(Math.min(idx, candidates.size() - 1));
      if (idx + 1 < candidates.size()) {
        cursors.put(bucketKey, idx + 1);
      } else {
        cursors.put(bucketKey, candidates.size() - 1);
      }
      return chosen;
    }

    private static boolean hasDistinctBodies(List<HarEntry> urlMatches) {
      if (urlMatches.size() < 2) return false;
      byte[] first = urlMatches.get(0).requestBody;
      for (int i = 1; i < urlMatches.size(); i++) {
        if (!bodiesEqual(first, urlMatches.get(i).requestBody)) return true;
      }
      return false;
    }

    private static boolean bodiesEqual(byte[] a, byte[] b) {
      boolean aEmpty = a == null || a.length == 0;
      boolean bEmpty = b == null || b.length == 0;
      if (aEmpty && bEmpty) return true;
      if (aEmpty || bEmpty) return false;
      return java.util.Arrays.equals(a, b);
    }

    private static int bodyHash(byte[] body) {
      return body == null ? 0 : java.util.Arrays.hashCode(body);
    }

    static HarStore parse(JSONObject root, String source) throws JSONException {
      JSONObject log = root.optJSONObject("log");
      if (log == null) {
        throw new IllegalArgumentException("invalid HAR: missing 'log' object");
      }
      JSONArray rawEntries = log.optJSONArray("entries");
      if (rawEntries == null) {
        throw new IllegalArgumentException("invalid HAR: missing 'log.entries' array");
      }
      List<HarEntry> list = new ArrayList<>(rawEntries.length());
      for (int i = 0; i < rawEntries.length(); i++) {
        list.add(HarEntry.parse(rawEntries.getJSONObject(i)));
      }
      return new HarStore(source, list);
    }
  }

  private static final class HarEntry {
    final String method;
    final String url;
    final byte[] requestBody;
    final int status;
    final String statusText;
    final String protocol;
    final List<HttpExchange.Header> responseHeaders;
    final String contentType;
    final byte[] responseBody;
    final String error;

    HarEntry(
        String method,
        String url,
        byte[] requestBody,
        int status,
        String statusText,
        String protocol,
        List<HttpExchange.Header> responseHeaders,
        String contentType,
        byte[] responseBody,
        String error) {
      this.method = method;
      this.url = url;
      this.requestBody = requestBody;
      this.status = status;
      this.statusText = statusText;
      this.protocol = protocol;
      this.responseHeaders = responseHeaders;
      this.contentType = contentType;
      this.responseBody = responseBody;
      this.error = error;
    }

    Decision toDecision() {
      if (status == 0 && error != null && !error.isBlank()) {
        return new Decision.Fail(FaultKind.IO_ERROR, error, 0L);
      }
      return new Decision.Respond(
          status, statusText, protocol, responseHeaders, contentType, responseBody, 0L);
    }

    static HarEntry parse(JSONObject entry) throws JSONException {
      JSONObject req = entry.getJSONObject("request");
      String method = req.getString("method").toUpperCase(Locale.ROOT);
      String url = req.getString("url");
      byte[] reqBody = null;
      JSONObject postData = req.optJSONObject("postData");
      if (postData != null && postData.has("text")) {
        String text = postData.optString("text", "");
        String comment = postData.optString("comment", "");
        String encoding = postData.optString("encoding", "");
        if ("base64".equalsIgnoreCase(encoding) || "base64".equalsIgnoreCase(comment)) {
          reqBody = Base64.getDecoder().decode(text);
        } else {
          reqBody = text.getBytes(StandardCharsets.UTF_8);
        }
      }

      JSONObject resp = entry.getJSONObject("response");
      int status = resp.optInt("status", 0);
      String statusText = resp.optString("statusText", "");
      if (statusText.isEmpty() && status > 0) statusText = defaultStatusText(status);
      String protocol = parseProtocol(resp.optString("httpVersion", "HTTP/1.1"));
      String error = resp.has("_error") && !resp.isNull("_error") ? resp.optString("_error") : null;

      List<HttpExchange.Header> headers = new ArrayList<>();
      String headerContentType = null;
      JSONArray rawHeaders = resp.optJSONArray("headers");
      if (rawHeaders != null) {
        for (int i = 0; i < rawHeaders.length(); i++) {
          JSONObject h = rawHeaders.getJSONObject(i);
          String name = h.getString("name");
          String value = h.optString("value", "");
          // HAR content.text is already decoded (gzip inflated), so drop framing/encoding headers
          // that would mislead OkHttp or the app about the replayed bytes.
          if (name.equalsIgnoreCase("Content-Encoding")
              || name.equalsIgnoreCase("Transfer-Encoding")
              || name.equalsIgnoreCase("Content-Length")) {
            continue;
          }
          if (headerContentType == null && name.equalsIgnoreCase("Content-Type")) {
            headerContentType = value;
          }
          headers.add(new HttpExchange.Header(name, value));
        }
      }

      byte[] respBody = new byte[0];
      String contentType = headerContentType;
      JSONObject content = resp.optJSONObject("content");
      if (content != null) {
        String mime = content.optString("mimeType", "");
        if (contentType == null && !mime.isBlank()) contentType = mime;
        if (content.has("text") && !content.isNull("text")) {
          String text = content.getString("text");
          String encoding = content.optString("encoding", "");
          if ("base64".equalsIgnoreCase(encoding)) {
            respBody = Base64.getDecoder().decode(text);
          } else {
            respBody = text.getBytes(StandardCharsets.UTF_8);
          }
        }
      }

      return new HarEntry(
          method, url, reqBody, status, statusText, protocol, headers, contentType, respBody, error);
    }

    private static String parseProtocol(String httpVersion) {
      if (httpVersion == null || httpVersion.isBlank()) return "http/1.1";
      String lower = httpVersion.trim().toLowerCase(Locale.ROOT);
      if (lower.equals("http/2") || lower.equals("http/2.0") || lower.equals("h2")) return "h2";
      if (lower.equals("http/1.0")) return "http/1.0";
      return "http/1.1";
    }
  }
}
