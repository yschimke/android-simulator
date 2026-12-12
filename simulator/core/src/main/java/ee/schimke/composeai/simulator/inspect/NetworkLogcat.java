package ee.schimke.composeai.simulator.inspect;

import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The network inspector's exchanges written to logcat, as OkHttp's {@code HttpLoggingInterceptor}
 * writes them, for any app whose OkHttp 5 the inspector hooks: no logging interceptor in the APK.
 * {@code --log-network <basic|headers|body>} from launch, or {@code http} with {@code
 * "logcat":"<level>"}; {@code none} stops it.
 *
 * <p>Each exchange is written once it ends (its body read or closed, or the call failed), under the
 * tag {@value #TAG}, request then response, at the inspector's place in the chain: after the app's
 * interceptors and OkHttp's bridge, so with the {@code Host}, {@code Accept-Encoding} and {@code
 * User-Agent} headers as sent and gzip bodies decoded. Credential headers ({@code Authorization},
 * {@code Cookie} and the like) are always written as {@code ██}: logcat leaves the simulator.
 */
public final class NetworkLogcat {

  /** As {@code HttpLoggingInterceptor.Level}. */
  public enum Level {
    NONE,
    BASIC,
    HEADERS,
    BODY;

    public static Level parse(String value) {
      try {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "network logcat level is none, basic, headers or body, not " + value);
      }
    }

    public String id() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** {@code --log-network}'s level. */
  public static final String PROPERTY = "composeai.simulator.logNetwork";

  public static final String TAG = "NetworkInspector";

  /** HttpLoggingInterceptor's mark for a redacted header value. */
  static final String REDACTED = "██";

  /** Logcat's longest message; longer bodies are split, as OkHttp's Android logger splits them. */
  static final int MAX_LOG_LENGTH = 4000;

  private static volatile Level level = Level.NONE;
  private static boolean listening;

  private NetworkLogcat() {}

  /** The launch's {@code --log-network}, if any. */
  static void install() {
    String value = System.getProperty(PROPERTY);
    if (value != null && !value.isEmpty()) set(Level.parse(value));
  }

  public static Level level() {
    return level;
  }

  /** Logs at [next] from the next exchange to end; any level but none turns recording on. */
  public static synchronized void set(Level next) {
    level = next;
    if (next == Level.NONE) return;
    if (!HttpInspector.recording()) HttpInspector.record(true);
    if (!listening) {
      listening = true;
      HttpInspector.addListener(NetworkLogcat::ended);
    }
  }

  private static void ended(HttpExchange exchange) {
    Level now = level;
    if (exchange == null || now == Level.NONE) return;
    HttpExchange.State state = exchange.state();
    if (state != HttpExchange.State.COMPLETE && state != HttpExchange.State.FAILED) return;
    for (String message : format(exchange, now)) {
      for (String chunk : chunks(message)) Log.i(TAG, chunk);
    }
  }

  /** [exchange]'s log messages at [level], each a {@code Log} call. Pure, for tests. */
  static List<String> format(HttpExchange e, Level level) {
    List<String> out = new ArrayList<>();
    if (level == Level.NONE) return out;
    boolean headers = level == Level.HEADERS || level == Level.BODY;
    boolean bodies = level == Level.BODY;
    String protocol = e.protocol() == null ? "" : " " + e.protocol();

    // The request.
    String requestSize =
        e.requestBody != null || e.requestBodySize > 0
            ? " (" + e.requestBodySize + "-byte body)"
            : "";
    out.add("--> " + e.method + " " + e.url + protocol + (headers ? "" : requestSize));
    if (headers) {
      for (HttpExchange.Header h : e.requestHeaders) out.add(header(h));
      if (!bodies || e.requestBody == null) {
        out.add("--> END " + e.method + (e.requestBodyOmitted != null && bodies
            ? " (" + e.requestBodyOmitted + ")"
            : ""));
      } else {
        String text = HttpInspector.utf8(e.requestBody);
        if (text == null) {
          out.add("--> END " + e.method + " (binary " + e.requestBody.length + "-byte body omitted)");
        } else {
          out.add("");
          out.add(text);
          out.add("--> END " + e.method + " (" + e.requestBody.length + "-byte body)");
        }
      }
    }

    // The response.
    if (e.state() == HttpExchange.State.FAILED) {
      out.add("<-- HTTP FAILED: " + e.error());
      return out;
    }
    String message = e.message() == null || e.message().isEmpty() ? "" : " " + e.message();
    String took = Math.round(e.totalMs()) + "ms";
    out.add(
        "<-- "
            + e.code()
            + message
            + " "
            + e.url
            + " ("
            + took
            + (headers ? "" : ", " + e.responseBytes() + "-byte body")
            + ")");
    if (!headers) return out;
    for (HttpExchange.Header h : e.responseHeaders()) out.add(header(h));
    byte[] raw = e.responseBody();
    if (!bodies || raw.length == 0) {
      out.add("<-- END HTTP");
      return out;
    }
    HttpInspector.Decoded decoded = HttpInspector.decode(raw, e.responseHeader("Content-Encoding"));
    String text = decoded.encoding() == null ? HttpInspector.utf8(decoded.bytes()) : null;
    if (text == null) {
      out.add("<-- END HTTP (binary " + decoded.bytes().length + "-byte body omitted)");
      return out;
    }
    out.add("");
    out.add(text);
    String truncated =
        e.responseTruncated() || decoded.truncated()
            ? ", truncated at " + HttpInspector.MAX_BODY + " bytes"
            : "";
    String gzipped =
        decoded.bytes().length != raw.length ? ", " + raw.length + "-gzipped-byte" : "";
    out.add("<-- END HTTP (" + took + ", " + decoded.bytes().length + "-byte" + gzipped + " body"
        + truncated + ")");
    return out;
  }

  private static String header(HttpExchange.Header h) {
    boolean credential =
        HttpInspector.CREDENTIAL_HEADERS.contains(h.name().toLowerCase(Locale.ROOT));
    return h.name() + ": " + (credential ? REDACTED : h.value());
  }

  /** [message] in pieces logcat keeps whole, split at line breaks where it can. */
  static List<String> chunks(String message) {
    List<String> out = new ArrayList<>();
    if (message.length() <= MAX_LOG_LENGTH) {
      out.add(message);
      return out;
    }
    int start = 0;
    while (start < message.length()) {
      int end = Math.min(start + MAX_LOG_LENGTH, message.length());
      if (end < message.length()) {
        int newline = message.lastIndexOf('\n', end);
        if (newline > start) end = newline;
      }
      out.add(message.substring(start, end));
      start = end < message.length() && message.charAt(end) == '\n' ? end + 1 : end;
    }
    return out;
  }
}
