package ee.schimke.composeai.simulator.inspect;

import ee.schimke.composeai.simulator.net.HostClock;
import ee.schimke.composeai.simulator.net.SocketLog;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Chrome's NetLog (what {@code chrome://net-export} writes, and the netlog viewer at
 * netlog-viewer.appspot.com opens) of what the network inspector saw: each HTTP exchange as a
 * {@code URL_REQUEST} source (its job, request and response headers, bytes read, and the net error
 * of a failure), and each socket as a {@code SOCKET} source (its connect, bytes sent and received,
 * and close). Format version 1, with the constants the viewer checks for ({@code logEventTypes},
 * {@code logSourceType}, {@code logEventPhase}, {@code netError}, {@code loadFlag}, {@code
 * addressFamily}, {@code clientInfo}, {@code timeTickOffset}); event times are milliseconds of the
 * host's monotonic clock, as strings.
 *
 * <p>Requests and sockets are not linked: OkHttp's interceptors do not say which pooled connection
 * carried a request. Credential headers are redacted unless asked, as net-export's "Strip private
 * information" does.
 */
final class NetLog {
  private NetLog() {}

  static final int PHASE_NONE = 0;
  static final int PHASE_BEGIN = 1;
  static final int PHASE_END = 2;

  /** Socket source ids start here, after any request's. */
  static final long SOCKET_IDS = 1_000_000_000L;

  /** The event types used, by Chrome's names; their numbers are this file's own. */
  static final List<String> EVENT_TYPES =
      List.of(
          "REQUEST_ALIVE",
          "URL_REQUEST_START_JOB",
          "HTTP_TRANSACTION_SEND_REQUEST",
          "HTTP_TRANSACTION_SEND_REQUEST_HEADERS",
          "HTTP_TRANSACTION_READ_HEADERS",
          "HTTP_TRANSACTION_READ_RESPONSE_HEADERS",
          "URL_REQUEST_JOB_BYTES_READ",
          "FAILED",
          "SOCKET_ALIVE",
          "TCP_CONNECT",
          "SOCKET_BYTES_SENT",
          "SOCKET_BYTES_RECEIVED",
          "SOCKET_CLOSED");

  static final List<String> SOURCE_TYPES = List.of("NONE", "URL_REQUEST", "SOCKET");

  /** Chrome's net error codes for what a Java client throws. */
  static final Map<String, Integer> NET_ERRORS = netErrors();

  private static Map<String, Integer> netErrors() {
    Map<String, Integer> errors = new LinkedHashMap<>();
    errors.put("ERR_FAILED", -2);
    errors.put("ERR_TIMED_OUT", -7);
    errors.put("ERR_CONNECTION_CLOSED", -100);
    errors.put("ERR_CONNECTION_RESET", -101);
    errors.put("ERR_CONNECTION_REFUSED", -102);
    errors.put("ERR_CONNECTION_ABORTED", -103);
    errors.put("ERR_NAME_NOT_RESOLVED", -105);
    errors.put("ERR_INTERNET_DISCONNECTED", -106);
    errors.put("ERR_ADDRESS_UNREACHABLE", -109);
    errors.put("ERR_EMPTY_RESPONSE", -324);
    return errors;
  }

  static JSONObject of(List<HttpExchange> exchanges, List<SocketLog.Event> sockets, boolean redact)
      throws JSONException {
    List<Timed> events = new ArrayList<>();
    for (HttpExchange e : exchanges) request(e, redact, events);
    sockets(sockets, events);
    events.sort(Comparator.comparingLong(t -> t.nanos));
    JSONArray array = new JSONArray();
    for (Timed t : events) array.put(t.event);
    return new JSONObject()
        .put("constants", constants())
        .put("events", array)
        .put("polledData", new JSONObject());
  }

  static JSONObject constants() throws JSONException {
    JSONObject types = new JSONObject();
    for (int i = 0; i < EVENT_TYPES.size(); i++) types.put(EVENT_TYPES.get(i), i);
    JSONObject sources = new JSONObject();
    for (int i = 0; i < SOURCE_TYPES.size(); i++) sources.put(SOURCE_TYPES.get(i), i);
    JSONObject phases =
        new JSONObject()
            .put("PHASE_NONE", PHASE_NONE)
            .put("PHASE_BEGIN", PHASE_BEGIN)
            .put("PHASE_END", PHASE_END);
    JSONObject errors = new JSONObject();
    for (Map.Entry<String, Integer> e : NET_ERRORS.entrySet()) errors.put(e.getKey(), e.getValue());
    JSONObject families =
        new JSONObject()
            .put("ADDRESS_FAMILY_UNSPECIFIED", 0)
            .put("ADDRESS_FAMILY_IPV4", 1)
            .put("ADDRESS_FAMILY_IPV6", 2);
    JSONObject client =
        new JSONObject()
            .put("name", "android-simulator")
            .put("version", "1")
            .put("cl", "")
            .put("version_mod", "")
            .put("official", "unofficial")
            .put("os_type", System.getProperty("os.name", ""))
            .put("command_line", "");
    return new JSONObject()
        .put("logFormatVersion", 1)
        .put("logEventTypes", types)
        .put("logSourceType", sources)
        .put("logEventPhase", phases)
        .put("netError", errors)
        .put("loadFlag", new JSONObject().put("NORMAL", 0))
        .put("loadState", new JSONObject().put("IDLE", 0))
        .put("addressFamily", families)
        .put("quicError", new JSONObject())
        .put("quicRstStreamError", new JSONObject())
        .put("certStatusFlag", new JSONObject())
        .put("certVerifierFlags", new JSONObject())
        .put("certVerifyFlags", new JSONObject())
        .put("certPathBuilderDigestPolicy", new JSONObject())
        .put("clientInfo", client)
        .put("timeTickOffset", String.valueOf(HostClock.BASE_MILLIS));
  }

  private static void request(HttpExchange e, boolean redact, List<Timed> out)
      throws JSONException {
    long start = e.startedNanos;
    long headers = e.waitMs() < 0 ? -1 : start + (long) (e.waitMs() * 1e6);
    long end = e.totalMs() < 0 ? Math.max(start, headers) : start + (long) (e.totalMs() * 1e6);
    JSONObject source = source(e.id, "URL_REQUEST", start);
    out.add(event(source, start, "REQUEST_ALIVE", PHASE_BEGIN, null));
    out.add(
        event(
            source,
            start,
            "URL_REQUEST_START_JOB",
            PHASE_BEGIN,
            new JSONObject()
                .put("url", e.url)
                .put("method", e.method)
                .put("load_flags", 0)
                .put("priority", "MEDIUM")));
    out.add(event(source, start, "HTTP_TRANSACTION_SEND_REQUEST", PHASE_BEGIN, null));
    JSONObject sent =
        new JSONObject()
            .put("line", e.method + " " + pathOf(e.url) + " " + version(e.protocol()) + "\r\n")
            .put("headers", lines(null, e.requestHeaders, redact));
    out.add(event(source, start, "HTTP_TRANSACTION_SEND_REQUEST_HEADERS", PHASE_NONE, sent));
    out.add(event(source, start, "HTTP_TRANSACTION_SEND_REQUEST", PHASE_END, null));
    out.add(event(source, start, "HTTP_TRANSACTION_READ_HEADERS", PHASE_BEGIN, null));
    if (headers >= 0) {
      String status = version(e.protocol()) + " " + e.code() + " " + nonNull(e.message());
      JSONObject received =
          new JSONObject().put("headers", lines(status.strip(), e.responseHeaders(), redact));
      out.add(
          event(source, headers, "HTTP_TRANSACTION_READ_RESPONSE_HEADERS", PHASE_NONE, received));
      out.add(event(source, headers, "HTTP_TRANSACTION_READ_HEADERS", PHASE_END, null));
      out.add(event(source, headers, "URL_REQUEST_START_JOB", PHASE_END, null));
    }
    if (e.responseBytes() > 0) {
      JSONObject read = new JSONObject().put("byte_count", e.responseBytes());
      byte[] kept = e.responseBody();
      if (kept.length > 0) read.put("bytes", Base64.getEncoder().encodeToString(kept));
      out.add(event(source, end, "URL_REQUEST_JOB_BYTES_READ", PHASE_NONE, read));
    }
    JSONObject done = null;
    if (e.error() != null) {
      done = new JSONObject().put("net_error", netError(e.error()));
      out.add(event(source, end, "FAILED", PHASE_NONE, done));
      if (headers < 0) {
        out.add(event(source, end, "HTTP_TRANSACTION_READ_HEADERS", PHASE_END, done));
        out.add(event(source, end, "URL_REQUEST_START_JOB", PHASE_END, done));
      }
    }
    if (e.state() == HttpExchange.State.COMPLETE || e.state() == HttpExchange.State.FAILED) {
      out.add(event(source, end, "REQUEST_ALIVE", PHASE_END, done));
    }
  }

  private static void sockets(List<SocketLog.Event> log, List<Timed> out) throws JSONException {
    Map<Long, JSONObject> sources = new LinkedHashMap<>();
    Set<Long> ended = new HashSet<>();
    for (SocketLog.Event s : log) {
      if (ended.contains(s.socket())) continue;
      JSONObject source =
          sources.computeIfAbsent(
              s.socket(), id -> sourceOrNull(SOCKET_IDS + id, "SOCKET", s.nanos()));
      switch (s.kind()) {
        case CONNECT_START -> {
          out.add(event(source, s.nanos(), "SOCKET_ALIVE", PHASE_BEGIN, null));
          JSONObject params = new JSONObject().put("address_list", new JSONArray().put(s.remote()));
          if (s.host() != null) params.put("host", s.host());
          out.add(event(source, s.nanos(), "TCP_CONNECT", PHASE_BEGIN, params));
        }
        case CONNECTED ->
            out.add(
                event(
                    source,
                    s.nanos(),
                    "TCP_CONNECT",
                    PHASE_END,
                    s.local() == null ? null : new JSONObject().put("source_address", s.local())));
        case CONNECT_FAILED -> {
          JSONObject failure = new JSONObject().put("net_error", netError(s.error()));
          out.add(event(source, s.nanos(), "TCP_CONNECT", PHASE_END, failure));
          out.add(event(source, s.nanos(), "SOCKET_ALIVE", PHASE_END, failure));
          ended.add(s.socket());
        }
        case SENT ->
            out.add(
                event(
                    source,
                    s.nanos(),
                    "SOCKET_BYTES_SENT",
                    PHASE_NONE,
                    new JSONObject().put("byte_count", s.bytes())));
        case RECEIVED ->
            out.add(
                event(
                    source,
                    s.nanos(),
                    "SOCKET_BYTES_RECEIVED",
                    PHASE_NONE,
                    new JSONObject().put("byte_count", s.bytes())));
        case CLOSED, CUT -> {
          out.add(event(source, s.nanos(), "SOCKET_CLOSED", PHASE_NONE, null));
          JSONObject why =
              s.kind() == SocketLog.Kind.CUT
                  ? new JSONObject().put("net_error", NET_ERRORS.get("ERR_CONNECTION_ABORTED"))
                  : null;
          out.add(event(source, s.nanos(), "SOCKET_ALIVE", PHASE_END, why));
          ended.add(s.socket());
        }
      }
    }
  }

  /** Chrome's code for a Java client's failure, from its exception's text. */
  static int netError(String error) {
    String e = error == null ? "" : error;
    String name;
    if (e.contains("UnknownHostException")) {
      name = "ERR_NAME_NOT_RESOLVED";
    } else if (e.contains("SocketTimeoutException") || e.contains("InterruptedIOException")) {
      name = "ERR_TIMED_OUT";
    } else if (e.contains("Connection refused")) {
      name = "ERR_CONNECTION_REFUSED";
    } else if (e.contains("Network is unreachable") || e.contains("ENETUNREACH")) {
      name = "ERR_ADDRESS_UNREACHABLE";
    } else if (e.contains("connection abort")) {
      name = "ERR_CONNECTION_ABORTED";
    } else if (e.contains("Connection reset")) {
      name = "ERR_CONNECTION_RESET";
    } else if (e.contains("unexpected end of stream")) {
      name = "ERR_EMPTY_RESPONSE";
    } else {
      name = "ERR_FAILED";
    }
    return NET_ERRORS.get(name);
  }

  private static JSONObject sourceOrNull(long id, String type, long nanos) {
    try {
      return source(id, type, nanos);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static JSONObject source(long id, String type, long nanos) throws JSONException {
    return new JSONObject()
        .put("id", id)
        .put("type", SOURCE_TYPES.indexOf(type))
        .put("start_time", ticks(nanos));
  }

  private static Timed event(
      JSONObject source, long nanos, String type, int phase, JSONObject params)
      throws JSONException {
    JSONObject event =
        new JSONObject()
            .put("phase", phase)
            .put("source", source)
            .put("time", ticks(nanos))
            .put("type", EVENT_TYPES.indexOf(type));
    if (params != null) event.put("params", params);
    return new Timed(nanos, event);
  }

  /** Milliseconds since {@link HostClock#BASE_NANOS}, as a string, as NetLog writes times. */
  static String ticks(long nanos) {
    return String.valueOf(Math.max(0, (nanos - HostClock.BASE_NANOS) / 1_000_000));
  }

  private static JSONArray lines(String first, List<HttpExchange.Header> headers, boolean redact) {
    JSONArray array = new JSONArray();
    if (first != null) array.put(first);
    for (HttpExchange.Header h : headers)
      array.put(h.name() + ": " + HttpInspector.value(h, redact));
    return array;
  }

  private static String pathOf(String url) {
    try {
      URI uri = URI.create(url);
      String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
      return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    } catch (IllegalArgumentException e) {
      return url;
    }
  }

  private static String version(String protocol) {
    return protocol == null ? "HTTP/1.1" : Har.httpVersion(protocol);
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }

  private record Timed(long nanos, JSONObject event) {}
}
