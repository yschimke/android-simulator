package ee.schimke.composeai.simulator.inspect;

import ee.schimke.composeai.simulator.Protocol;
import ee.schimke.composeai.simulator.net.HostClock;
import ee.schimke.composeai.simulator.net.OkHttpHook;
import ee.schimke.composeai.simulator.net.SocketLog;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The network inspector: what the app's OkHttp 5 sent and received, kept for the {@code http}
 * command, the {@code http} event, the window's Network panel and a HAR export.
 *
 * <p>Off until asked ({@code --inspect-network}, {@code http record}, or the window's panel):
 * {@link #networkInterceptors} then hands the app's own list back as it is, so a call made while
 * not recording runs exactly as it would without the simulator. See {@link OkHttpHook} for how
 * calls get here, and {@link OkHttpTap} for what is copied.
 *
 * <p>Inside the sandbox, with no reference to OkHttp of its own, so loading it (the {@code http}
 * command of an app with no OkHttp) links nothing of the app's.
 */
public final class HttpInspector {

  /** {@code true} starts the simulator recording ({@code --inspect-network}). */
  public static final String RECORD_PROPERTY = "composeai.simulator.inspectNetwork";

  /** The most body bytes kept per direction of an exchange. */
  public static final int MAX_BODY = 1 << 20;

  /** The most exchanges kept; the oldest go first. */
  static final int MAX_EXCHANGES = 1000;

  /** Header values replaced in what leaves the simulator unless asked ({@code redact: false}). */
  static final Set<String> CREDENTIAL_HEADERS =
      Set.of("authorization", "proxy-authorization", "cookie", "set-cookie");

  static final String REDACTED = "<redacted>";

  private static volatile boolean recording = Boolean.getBoolean(RECORD_PROPERTY);
  private static final AtomicLong ids = new AtomicLong();
  private static final ArrayDeque<HttpExchange> exchanges = new ArrayDeque<>();
  private static final List<Consumer<HttpExchange>> listeners = new CopyOnWriteArrayList<>();
  private static volatile String lastFailure;

  private HttpInspector() {}

  /**
   * Called by OkHttp 5's rewritten {@code RealCall} with the client's network interceptors, once
   * per call: [appList] itself unless recording, else a copy with the inspector last.
   */
  public static List<Object> networkInterceptors(List<Object> appList) {
    if (!recording) return appList;
    try {
      List<Object> list = new ArrayList<>(appList.size() + 1);
      list.addAll(appList);
      list.add(OkHttpTap.INSTANCE);
      return list;
    } catch (RuntimeException | LinkageError e) {
      inspectorFailed(e);
      return appList;
    }
  }

  /** Turns recording on or off; calls already under way keep what they started with. */
  public static void record(boolean on) {
    recording = on;
    SocketLog.record(on);
    for (Consumer<HttpExchange> l : listeners) l.accept(null);
  }

  public static boolean recording() {
    return recording;
  }

  /**
   * Calls [listener] on OkHttp's thread each time an exchange starts or ends, and with null when
   * the list is cleared or recording changes.
   */
  public static void addListener(Consumer<HttpExchange> listener) {
    listeners.add(listener);
  }

  public static void removeListener(Consumer<HttpExchange> listener) {
    listeners.remove(listener);
  }

  /** The exchanges kept, oldest first. */
  public static List<HttpExchange> exchanges() {
    synchronized (exchanges) {
      return new ArrayList<>(exchanges);
    }
  }

  public static void clear() {
    synchronized (exchanges) {
      exchanges.clear();
    }
    SocketLog.clear();
    for (Consumer<HttpExchange> l : listeners) l.accept(null);
  }

  /** What {@link OkHttpHook} decided for the app's OkHttp; null before OkHttp loaded. */
  public static String hook() {
    return System.getProperty(OkHttpHook.STATUS_PROPERTY);
  }

  static HttpExchange started(
      String method,
      String url,
      List<HttpExchange.Header> headers,
      String type,
      byte[] body,
      long bodySize,
      String omitted) {
    HttpExchange exchange =
        new HttpExchange(
            ids.incrementAndGet(),
            HostClock.millis(),
            HostClock.nanos(),
            method,
            url,
            headers,
            type,
            body,
            bodySize,
            omitted);
    synchronized (exchanges) {
      exchanges.addLast(exchange);
      while (exchanges.size() > MAX_EXCHANGES) exchanges.removeFirst();
    }
    for (Consumer<HttpExchange> l : listeners) l.accept(exchange);
    return exchange;
  }

  static void finished(HttpExchange exchange, String failure) {
    if (!exchange.finish(HostClock.nanos(), failure)) return;
    for (Consumer<HttpExchange> l : listeners) l.accept(exchange);
  }

  static void inspectorFailed(Throwable t) {
    lastFailure = String.valueOf(t);
  }

  /**
   * The control channel's {@code http}: {@code record} (true/false), {@code clear}, {@code
   * exchange} (one exchange in full, by the id listed; not {@code id}, which is the command's own),
   * {@code har} (a path to write the kept exchanges to), {@code netlog} (a path for a Chrome NetLog
   * of them and the sockets), {@code redact} (false keeps credential headers), {@code limit} (the
   * summaries listed, newest; default 50).
   */
  public static JSONObject command(JSONObject c) throws IOException, org.json.JSONException {
    String op = c.optString("op", "").trim();
    if (!op.isEmpty()) {
      return handleMitmOp(op, c);
    }
    if (c.has("record")) record(c.getBoolean("record"));
    if (c.optBoolean("clear", false)) clear();
    boolean redact = c.optBoolean("redact", true);
    if (c.has("exchange")) {
      long id = c.getLong("exchange");
      for (HttpExchange e : exchanges()) {
        if (e.id == id) return detail(e, redact);
      }
      throw new IllegalArgumentException(
          "no exchange " + id + " (kept: the last " + MAX_EXCHANGES + ")");
    }
    JSONObject status = status();
    if (c.has("netlog")) {
      File file = new File(c.getString("netlog"));
      writeNetLog(file, exchanges(), redact);
      put(status, "netlog", file.getPath());
    }
    if (c.has("har")) {
      File file = new File(c.getString("har"));
      writeHar(file, exchanges(), redact);
      put(status, "har", file.getPath());
    }
    List<HttpExchange> all = exchanges();
    int limit = c.optInt("limit", 50);
    JSONArray list = new JSONArray();
    for (int i = Math.max(0, all.size() - limit); i < all.size(); i++) {
      list.put(summary(all.get(i)));
    }
    put(status, "exchanges", list);
    return status;
  }

  private static JSONObject handleMitmOp(String op, JSONObject c)
      throws IOException, org.json.JSONException {
    switch (op) {
      case "mitm":
        if (c.has("enabled")) {
          if (c.getBoolean("enabled")) {
            ee.schimke.composeai.simulator.net.HttpMitmProxy.start();
          } else {
            ee.schimke.composeai.simulator.net.HttpMitmProxy.stop();
          }
        }
        return ee.schimke.composeai.simulator.net.HttpMitmProxy.statusJson();
      case "addRule":
        {
          ee.schimke.composeai.simulator.net.HttpRewriteRules.Rule rule =
              ee.schimke.composeai.simulator.net.HttpMitmProxy.rules().add(c);
          if (c.optBoolean("autoStartMitm", true)
              && !ee.schimke.composeai.simulator.net.HttpMitmProxy.isRunning()) {
            ee.schimke.composeai.simulator.net.HttpMitmProxy.start();
          }
          JSONObject out = ee.schimke.composeai.simulator.net.HttpMitmProxy.statusJson();
          out.put("rule", rule.toJson());
          return out;
        }
      case "removeRule":
        {
          boolean removed =
              ee.schimke.composeai.simulator.net.HttpMitmProxy.rules().remove(c.getString("id"));
          JSONObject out = ee.schimke.composeai.simulator.net.HttpMitmProxy.statusJson();
          out.put("removed", removed);
          return out;
        }
      case "clearRules":
        ee.schimke.composeai.simulator.net.HttpMitmProxy.rules().clear();
        return ee.schimke.composeai.simulator.net.HttpMitmProxy.statusJson();
      case "rules":
        return ee.schimke.composeai.simulator.net.HttpMitmProxy.statusJson();
      case "mitmExchanges":
        {
          JSONObject out = ee.schimke.composeai.simulator.net.HttpMitmProxy.statusJson();
          out.put("mitmExchanges", ee.schimke.composeai.simulator.net.HttpMitmProxy.exchangesJson());
          return out;
        }
      case "clearMitmExchanges":
        ee.schimke.composeai.simulator.net.HttpMitmProxy.clearExchanges();
        return ee.schimke.composeai.simulator.net.HttpMitmProxy.statusJson();
      default:
        throw new IllegalArgumentException(
            "unknown http op: "
                + op
                + " (expected mitm|addRule|removeRule|clearRules|rules|mitmExchanges|clearMitmExchanges)");
    }
  }

  /** Recording, the hook's state and the count kept. */
  public static JSONObject status() {
    return new Protocol.Json()
        .put("recording", recording)
        .put("hook", hook() == null ? "OkHttp not loaded" : hook())
        .put("kept", exchanges().size())
        .put("inspectorError", lastFailure)
        .object();
  }

  /** The {@code http} event's body, and each listed exchange. */
  public static JSONObject summary(HttpExchange e) {
    return new Protocol.Json()
        .put("id", e.id)
        .put("state", e.state().name().toLowerCase(Locale.ROOT))
        .put("method", e.method)
        .put("url", e.url)
        .put("code", e.code() == 0 ? null : e.code())
        .put("protocol", e.protocol())
        .put("bytes", e.responseBytes())
        .put("ms", e.totalMs() < 0 ? null : Math.round(e.totalMs()))
        .put("error", e.error())
        .object();
  }

  static JSONObject detail(HttpExchange e, boolean redact) {
    JSONObject out = summary(e);
    put(out, "message", e.message());
    put(out, "waitMs", e.waitMs() < 0 ? null : e.waitMs());
    put(out, "requestHeaders", headersJson(e.requestHeaders, redact));
    put(out, "responseHeaders", headersJson(e.responseHeaders(), redact));
    put(out, "requestBody", body(e.requestBody, e.requestContentType, null, e.requestBodyOmitted));
    put(
        out,
        "responseBody",
        body(
            e.responseBody(),
            e.responseContentType(),
            e.responseHeader("Content-Encoding"),
            e.responseTruncated() ? "truncated at " + MAX_BODY + " bytes" : null));
    return out;
  }

  private static JSONArray headersJson(List<HttpExchange.Header> headers, boolean redact) {
    JSONArray array = new JSONArray();
    for (HttpExchange.Header h : headers) {
      array.put(new Protocol.Json().put("name", h.name()).put("value", value(h, redact)).object());
    }
    return array;
  }

  static String value(HttpExchange.Header h, boolean redact) {
    return redact && CREDENTIAL_HEADERS.contains(h.name().toLowerCase(Locale.ROOT))
        ? REDACTED
        : h.value();
  }

  /** A body as {@code text}, or {@code base64} when not UTF-8; gzip decoded. */
  static JSONObject body(byte[] raw, String type, String encoding, String note) {
    Protocol.Json out = new Protocol.Json().put("mimeType", type).put("note", note);
    if (raw == null) return out.object();
    Decoded decoded = decode(raw, encoding);
    out.put("size", decoded.bytes.length);
    if (decoded.encoding != null) out.put("contentEncoding", decoded.encoding);
    if (decoded.truncated) out.put("note", "decoded body truncated at " + MAX_BODY + " bytes");
    String text = utf8(decoded.bytes);
    if (text != null) {
      out.put("text", text);
    } else {
      out.put("text", Base64.getEncoder().encodeToString(decoded.bytes)).put("encoding", "base64");
    }
    return out.object();
  }

  /** [bytes] decoded, and the content encoding still on them when it could not be undone. */
  record Decoded(byte[] bytes, String encoding, boolean truncated) {}

  static Decoded decode(byte[] raw, String encoding) {
    if (encoding == null || encoding.isBlank() || encoding.equalsIgnoreCase("identity")) {
      return new Decoded(raw, null, false);
    }
    if (!encoding.equalsIgnoreCase("gzip")) return new Decoded(raw, encoding, false);
    // Inflated to MAX_BODY at most: a small compressed body can expand without bound.
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    boolean truncated = false;
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(raw))) {
      byte[] chunk = new byte[8192];
      int n;
      while ((n = in.read(chunk, 0, Math.min(chunk.length, MAX_BODY - out.size()))) > 0) {
        out.write(chunk, 0, n);
        if (out.size() >= MAX_BODY) {
          truncated = in.read() >= 0;
          break;
        }
      }
    } catch (IOException e) {
      // The captured bytes were truncated at MAX_BODY: what inflated so far.
      if (out.size() == 0) return new Decoded(raw, encoding, false);
    }
    return new Decoded(out.toByteArray(), null, truncated);
  }

  /** [bytes] as UTF-8 text, or null when they are not. */
  static String utf8(byte[] bytes) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /** [o] with [key] set to [value] (null as JSON null). */
  static void put(JSONObject o, String key, Object value) {
    try {
      o.put(key, value == null ? JSONObject.NULL : value);
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Writes [list], and the sockets recorded with them, as a Chrome NetLog, which the netlog viewer
   * opens.
   */
  public static void writeNetLog(File file, List<HttpExchange> list, boolean redact)
      throws IOException {
    File parent = file.getAbsoluteFile().getParentFile();
    if (parent != null) parent.mkdirs();
    try {
      Files.writeString(file.toPath(), NetLog.of(list, SocketLog.events(), redact).toString());
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Writes [list] as a HAR 1.2 file, which Chrome DevTools and HAR viewers import. */
  public static void writeHar(File file, List<HttpExchange> list, boolean redact)
      throws IOException {
    File parent = file.getAbsoluteFile().getParentFile();
    if (parent != null) parent.mkdirs();
    try {
      Files.writeString(file.toPath(), Har.of(list, redact).toString(2));
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
