package ee.schimke.composeai.simulator.net;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Thread-safe registry of HTTP/HTTPS mock and rewrite rules evaluated by {@link HttpMitmProxy}.
 *
 * <p>Each rule matches by optional {@code method}, {@code host} (exact or {@code *.suffix}), and
 * {@code path} (exact, {@code prefix*}, or {@code regex:...}). A matching rule either short-
 * circuits the exchange with a synthetic {@code mock} response, or forwards the request upstream
 * and mutates request headers / response status / response headers / response body (including JSON
 * deep-merge for feature-flag payloads like Statsig, LaunchDarkly, or custom config endpoints).
 */
public final class HttpRewriteRules {

  private final CopyOnWriteArrayList<Rule> rules = new CopyOnWriteArrayList<>();
  private final AtomicInteger nextId = new AtomicInteger();

  public Rule add(JSONObject spec) {
    String id = spec.optString("id", "").trim();
    if (id.isEmpty()) id = "rule-" + nextId.incrementAndGet();
    String method = blankToNull(spec.optString("method", ""));
    String host = blankToNull(spec.optString("host", ""));
    String path = blankToNull(spec.optString("path", ""));
    boolean enabled = spec.optBoolean("enabled", true);

    MockSpec mock = spec.has("mock") && !spec.isNull("mock") ? parseMock(spec.optJSONObject("mock")) : null;
    RewriteSpec rewrite =
        spec.has("rewrite") && !spec.isNull("rewrite")
            ? parseRewrite(spec.optJSONObject("rewrite"))
            : null;
    if (mock == null && rewrite == null) {
      throw new IllegalArgumentException("http rule requires either 'mock' or 'rewrite'");
    }
    Rule rule = new Rule(id, method, host, path, enabled, mock, rewrite);
    remove(id);
    rules.add(rule);
    return rule;
  }

  public boolean remove(String id) {
    if (id == null || id.isEmpty()) return false;
    return rules.removeIf(r -> r.id.equals(id));
  }

  public void clear() {
    rules.clear();
  }

  public List<Rule> all() {
    return Collections.unmodifiableList(new ArrayList<>(rules));
  }

  public boolean isEmpty() {
    return rules.isEmpty();
  }

  /** Whether any enabled mock rule matches {@code host} (so MITM can answer even offline). */
  public boolean hasMockForHost(String host) {
    if (host == null) return false;
    for (Rule r : rules) {
      if (r.enabled && r.mock != null && r.matchesHost(host)) return true;
    }
    return false;
  }

  /** First enabled rule matching the request, or null. */
  public Rule match(String method, String host, String path) {
    for (Rule r : rules) {
      if (r.enabled && r.matches(method, host, path)) return r;
    }
    return null;
  }

  public JSONArray toJson() {
    JSONArray arr = new JSONArray();
    for (Rule r : rules) arr.put(r.toJson());
    return arr;
  }

  public static final class Rule {
    public final String id;
    public final String method;
    public final String host;
    public final String path;
    private final Pattern pathRegex;
    public final boolean enabled;
    public final MockSpec mock;
    public final RewriteSpec rewrite;
    public final AtomicLong hits = new AtomicLong();

    Rule(
        String id,
        String method,
        String host,
        String path,
        boolean enabled,
        MockSpec mock,
        RewriteSpec rewrite) {
      this.id = id;
      this.method = method == null ? null : method.toUpperCase(Locale.ROOT);
      this.host = host == null ? null : host.toLowerCase(Locale.ROOT);
      this.path = path;
      this.pathRegex =
          path != null && path.startsWith("regex:") ? Pattern.compile(path.substring(6)) : null;
      this.enabled = enabled;
      this.mock = mock;
      this.rewrite = rewrite;
    }

    public boolean matches(String reqMethod, String reqHost, String reqPath) {
      if (method != null && (reqMethod == null || !method.equalsIgnoreCase(reqMethod))) {
        return false;
      }
      if (!matchesHost(reqHost)) return false;
      return matchesPath(reqPath);
    }

    boolean matchesHost(String reqHost) {
      if (host == null) return true;
      if (reqHost == null) return false;
      String h = reqHost.toLowerCase(Locale.ROOT);
      int colon = h.indexOf(':');
      if (colon > 0) h = h.substring(0, colon);
      if (host.startsWith("*.")) {
        String suffix = host.substring(1);
        return h.endsWith(suffix) || h.equals(host.substring(2));
      }
      return h.equals(host);
    }

    boolean matchesPath(String reqPath) {
      if (path == null) return true;
      String p = reqPath == null ? "/" : reqPath;
      if (pathRegex != null) return pathRegex.matcher(p).find();
      if (path.endsWith("*")) {
        return p.startsWith(path.substring(0, path.length() - 1));
      }
      int q = p.indexOf('?');
      String pathOnly = q >= 0 ? p.substring(0, q) : p;
      return p.equals(path) || pathOnly.equals(path);
    }

    public JSONObject toJson() {
      JSONObject o = new JSONObject();
      try {
        o.put("id", id);
        if (method != null) o.put("method", method);
        if (host != null) o.put("host", host);
        if (path != null) o.put("path", path);
        o.put("enabled", enabled);
        o.put("kind", mock != null ? "mock" : "rewrite");
        o.put("hits", hits.get());
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return o;
    }
  }

  public static final class MockSpec {
    public final int status;
    public final String reason;
    public final Map<String, String> headers;
    public final byte[] body;
    public final String contentType;

    MockSpec(
        int status, String reason, Map<String, String> headers, byte[] body, String contentType) {
      this.status = status;
      this.reason = reason;
      this.headers = headers;
      this.body = body;
      this.contentType = contentType;
    }
  }

  public static final class RewriteSpec {
    public final Map<String, String> setRequestHeaders;
    public final List<String> removeRequestHeaders;
    public final Integer status;
    public final Map<String, String> setResponseHeaders;
    public final List<String> removeResponseHeaders;
    public final byte[] replaceBody;
    public final JSONObject jsonMerge;
    public final String bodyFind;
    public final String bodyReplace;
    public final boolean bodyFindRegex;

    RewriteSpec(
        Map<String, String> setRequestHeaders,
        List<String> removeRequestHeaders,
        Integer status,
        Map<String, String> setResponseHeaders,
        List<String> removeResponseHeaders,
        byte[] replaceBody,
        JSONObject jsonMerge,
        String bodyFind,
        String bodyReplace,
        boolean bodyFindRegex) {
      this.setRequestHeaders = setRequestHeaders;
      this.removeRequestHeaders = removeRequestHeaders;
      this.status = status;
      this.setResponseHeaders = setResponseHeaders;
      this.removeResponseHeaders = removeResponseHeaders;
      this.replaceBody = replaceBody;
      this.jsonMerge = jsonMerge;
      this.bodyFind = bodyFind;
      this.bodyReplace = bodyReplace;
      this.bodyFindRegex = bodyFindRegex;
    }

    /** Applies body mutations (replace, JSON deep-merge, or text/regex replace) to decoded bytes. */
    public byte[] applyToBody(byte[] original) {
      if (replaceBody != null) return replaceBody;
      byte[] current = original == null ? new byte[0] : original;
      if (jsonMerge != null) {
        String text = new String(current, StandardCharsets.UTF_8).trim();
        if (text.startsWith("{")) {
          try {
            JSONObject root = new JSONObject(text);
            deepMerge(root, jsonMerge);
            current = root.toString().getBytes(StandardCharsets.UTF_8);
          } catch (JSONException ignored) {
            // Non-JSON body: leave unchanged.
          }
        }
      }
      if (bodyFind != null && bodyReplace != null) {
        String text = new String(current, StandardCharsets.UTF_8);
        String updated =
            bodyFindRegex
                ? Pattern.compile(bodyFind).matcher(text).replaceAll(bodyReplace)
                : text.replace(bodyFind, bodyReplace);
        current = updated.getBytes(StandardCharsets.UTF_8);
      }
      return current;
    }
  }

  /** Recursively merges {@code patch} into {@code target} (RFC 7396 JSON Merge Patch semantics). */
  public static void deepMerge(JSONObject target, JSONObject patch) throws JSONException {
    Iterator<String> keys = patch.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      Object val = patch.get(key);
      if (val == JSONObject.NULL) {
        target.remove(key);
      } else if (val instanceof JSONObject patchObj) {
        Object existing = target.opt(key);
        if (existing instanceof JSONObject existingObj) {
          deepMerge(existingObj, patchObj);
        } else {
          target.put(key, new JSONObject(patchObj.toString()));
        }
      } else {
        target.put(key, val);
      }
    }
  }

  private static MockSpec parseMock(JSONObject o) {
    if (o == null) throw new IllegalArgumentException("mock must be an object");
    int status = o.optInt("status", 200);
    String reason = o.optString("reason", defaultReason(status));
    Map<String, String> headers = stringMap(o.optJSONObject("headers"));
    String contentType = blankToNull(o.optString("contentType", ""));
    byte[] body;
    if (o.has("bodyBase64") && !o.isNull("bodyBase64")) {
      body = Base64.getDecoder().decode(o.optString("bodyBase64"));
    } else if (o.has("json") && !o.isNull("json")) {
      body = String.valueOf(o.opt("json")).getBytes(StandardCharsets.UTF_8);
      if (contentType == null) contentType = "application/json; charset=utf-8";
    } else if (o.has("body") && !o.isNull("body")) {
      body = o.optString("body").getBytes(StandardCharsets.UTF_8);
      if (contentType == null) contentType = "text/plain; charset=utf-8";
    } else {
      body = new byte[0];
    }
    return new MockSpec(status, reason, headers, body, contentType);
  }

  private static RewriteSpec parseRewrite(JSONObject o) {
    if (o == null) throw new IllegalArgumentException("rewrite must be an object");
    Map<String, String> setReq = stringMap(o.optJSONObject("setRequestHeaders"));
    List<String> remReq = stringList(o.optJSONArray("removeRequestHeaders"));
    Integer status = o.has("status") && !o.isNull("status") ? o.optInt("status") : null;
    Map<String, String> setResp = stringMap(o.optJSONObject("setResponseHeaders"));
    List<String> remResp = stringList(o.optJSONArray("removeResponseHeaders"));
    byte[] replaceBody = null;
    if (o.has("replaceBodyBase64") && !o.isNull("replaceBodyBase64")) {
      replaceBody = Base64.getDecoder().decode(o.optString("replaceBodyBase64"));
    } else if (o.has("replaceBody") && !o.isNull("replaceBody")) {
      replaceBody = o.optString("replaceBody").getBytes(StandardCharsets.UTF_8);
    }
    JSONObject jsonMerge = o.optJSONObject("jsonMerge");
    String bodyFind = blankToNull(o.optString("bodyFind", ""));
    String bodyReplace = o.has("bodyReplace") && !o.isNull("bodyReplace") ? o.optString("bodyReplace") : null;
    boolean bodyFindRegex = o.optBoolean("bodyFindRegex", false);
    return new RewriteSpec(
        setReq,
        remReq,
        status,
        setResp,
        remResp,
        replaceBody,
        jsonMerge,
        bodyFind,
        bodyReplace,
        bodyFindRegex);
  }

  private static Map<String, String> stringMap(JSONObject o) {
    if (o == null) return Collections.emptyMap();
    Map<String, String> out = new LinkedHashMap<>();
    Iterator<String> keys = o.keys();
    while (keys.hasNext()) {
      String k = keys.next();
      out.put(k, String.valueOf(o.opt(k)));
    }
    return Collections.unmodifiableMap(out);
  }

  private static List<String> stringList(JSONArray arr) {
    if (arr == null) return Collections.emptyList();
    List<String> out = new ArrayList<>(arr.length());
    for (int i = 0; i < arr.length(); i++) {
      String s = arr.optString(i, "").trim();
      if (!s.isEmpty()) out.add(s);
    }
    return Collections.unmodifiableList(out);
  }

  private static String blankToNull(String s) {
    if (s == null) return null;
    String t = s.trim();
    return t.isEmpty() ? null : t;
  }

  static String defaultReason(int status) {
    return switch (status) {
      case 200 -> "OK";
      case 201 -> "Created";
      case 204 -> "No Content";
      case 301 -> "Moved Permanently";
      case 302 -> "Found";
      case 304 -> "Not Modified";
      case 400 -> "Bad Request";
      case 401 -> "Unauthorized";
      case 403 -> "Forbidden";
      case 404 -> "Not Found";
      case 429 -> "Too Many Requests";
      case 500 -> "Internal Server Error";
      case 502 -> "Bad Gateway";
      case 503 -> "Service Unavailable";
      default -> "Status " + status;
    };
  }
}
