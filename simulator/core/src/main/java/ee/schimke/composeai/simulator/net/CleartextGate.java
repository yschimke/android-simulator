package ee.schimke.composeai.simulator.net;

import java.io.IOException;
import java.net.UnknownServiceException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * The app's network security configuration ({@link NetworkSecurityConfig}) applied to its real
 * traffic: plain-HTTP requests to a host whose configuration does not permit cleartext fail as on a
 * device, where the HTTP stacks ask {@code NetworkSecurityPolicy} before they send. OkHttp's with
 * {@code java.net.UnknownServiceException: CLEARTEXT communication to <host> not permitted by
 * network security policy}; {@code HttpURLConnection} (and what is built on it) with {@code
 * java.io.IOException: Cleartext HTTP traffic to <host> not permitted}.
 *
 * <p>The JVM's HTTP stacks do not ask, so the check is in {@link NetworkGate}'s seams: its {@code
 * ProxySelector} refuses an {@code http://} URI before {@code HttpURLConnection} connects ({@link
 * #uriRefusal}), and {@link GatedSocketImpl} refuses a socket whose first bytes written start an
 * HTTP/1.x request (or HTTP/2's cleartext preface) ({@link #refusal}): OkHttp's. The host is the
 * request URL's, as Android checks it: the name the socket connected by, or a proxied request's
 * absolute URL; never the {@code Host} header, which an app may set to anything. A TLS
 * handshake, a proxy {@code CONNECT}, and any other protocol on a raw socket pass, as Android
 * applies the policy to HTTP and not to sockets. Unlike a device, the TCP connection has already
 * been made when the request is refused: a server that is down fails the connect first.
 *
 * <p>Only the app's own requests are refused: those with a class from the APK on the stack ({@link
 * #appCode}). The simulator's own fetches (map tiles, fonts) are the host's, not the app's.
 */
public final class CleartextGate {

  private static volatile NetworkSecurityConfig config;
  private static volatile boolean enforce = true;
  private static volatile Predicate<Class<?>> appCode;
  /** {@code host:port}s plain HTTP may always go to ({@link #permit}). */
  private static final Set<String> permitted = new ConcurrentSkipListSet<>();

  private static final AtomicLong refused = new AtomicLong();
  private static final Deque<Map<String, Object>> recent = new ArrayDeque<>();
  private static final int RECENT = 20;

  private static final StackWalker WALKER =
      StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

  private CleartextGate() {}

  /** The app's configuration; null (the default) permits everything. */
  public static void install(NetworkSecurityConfig config) {
    CleartextGate.config = config;
  }

  public static NetworkSecurityConfig config() {
    return config;
  }

  /** Whether plain-HTTP requests the configuration does not permit are refused (default true). */
  public static void enforce(boolean enforce) {
    CleartextGate.enforce = enforce;
  }

  public static boolean enforcing() {
    return enforce;
  }

  /**
   * Which classes are the app's: a request is refused only with one on the stack. Null (the
   * default) counts every caller as the app's.
   */
  public static void appCode(Predicate<Class<?>> appCode) {
    CleartextGate.appCode = appCode;
  }

  /**
   * Lets plain HTTP through to [host] at [port] whatever the app's configuration says: a server the
   * person running the simulator put there for the app (a Firebase emulator), which a device build
   * would list in its config. Nothing else at [host] is let through.
   */
  public static void permit(String host, int port) {
    permitted.add(hostOf(host) + ":" + port);
  }

  /** Forgets every {@link #permit}. */
  static void clearPermitted() {
    permitted.clear();
  }

  private static boolean permitted(String host, int port) {
    return port > 0 && permitted.contains(host + ":" + port);
  }

  /**
   * {@code NetworkSecurityPolicy.isCleartextTrafficPermitted(host)}: true with no configuration. It
   * names no port, so a host with one {@link #permit permitted} port is permitted here (OkHttp asks
   * before it connects) and its other ports are refused at the socket.
   */
  public static boolean isCleartextTrafficPermitted(String host) {
    NetworkSecurityConfig c = config;
    if (c == null || c.isCleartextTrafficPermitted(host)) return true;
    if (host == null || permitted.isEmpty()) return false;
    String prefix = hostOf(host) + ":";
    return permitted.stream()
        .anyMatch(p -> p.startsWith(prefix) && p.lastIndexOf(':') == prefix.length() - 1);
  }

  /** {@code NetworkSecurityPolicy.isCleartextTrafficPermitted()}: true with no configuration. */
  public static boolean isCleartextTrafficPermitted() {
    NetworkSecurityConfig c = config;
    return c == null || c.isCleartextTrafficPermitted();
  }

  /**
   * The exception a cleartext HTTP request for [host] ({@link #cleartextHttpHost}) fails with, or
   * null when it may go: when it is from the app and the host's configuration forbids cleartext.
   * [port] is the one it goes to, or -1 when that is not known.
   */
  static IOException refusal(String host, int port) {
    NetworkSecurityConfig c = config;
    if (c == null || !enforce || host == null || c.isCleartextTrafficPermitted(host)) return null;
    if (permitted(host, port)) return null;
    Caller caller = caller();
    if (!caller.app) return null;
    return refused(c, host, caller);
  }

  /**
   * The exception a request for [uri] fails with before it connects, or null: for {@code
   * HttpURLConnection} and the JDK's other clients, which ask the {@code ProxySelector} for an
   * {@code http://} URI first and would otherwise report a refused write only as {@code Error
   * writing to server}. OkHttp's requests are left to the socket ({@link #refusal}): an exception
   * from its proxy selection would have it retry without end.
   */
  static IOException uriRefusal(java.net.URI uri) {
    NetworkSecurityConfig c = config;
    if (c == null || !enforce || uri == null || !"http".equalsIgnoreCase(uri.getScheme())) {
      return null;
    }
    String host = uri.getHost();
    if (host == null || c.isCleartextTrafficPermitted(hostOf(host))) return null;
    if (permitted(hostOf(host), uri.getPort() < 0 ? 80 : uri.getPort())) return null;
    Caller caller = caller();
    if (!caller.app || caller.okhttp) return null;
    return refused(c, hostOf(host), caller);
  }

  /** Whether the request being made on this thread is OkHttp's. */
  static boolean fromOkHttp() {
    return caller().okhttp;
  }

  private static IOException refused(NetworkSecurityConfig c, String host, Caller caller) {
    refused.incrementAndGet();
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("host", host);
    entry.put("client", caller.okhttp ? "okhttp" : "httpurlconnection");
    entry.put("config", c.decide(host).get("config"));
    synchronized (recent) {
      recent.addLast(entry);
      while (recent.size() > RECENT) recent.removeFirst();
    }
    return caller.okhttp
        ? new UnknownServiceException(
            "CLEARTEXT communication to " + host + " not permitted by network security policy")
        : new IOException("Cleartext HTTP traffic to " + host + " not permitted");
  }

  /** Whether it enforces, how many requests it refused, and the last few: host, client, config. */
  public static Map<String, Object> state() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("enforce", enforce);
    out.put("refused", refused.get());
    if (!permitted.isEmpty()) out.put("permitted", new ArrayList<Object>(permitted));
    List<Object> last;
    synchronized (recent) {
      last = new ArrayList<>(recent);
    }
    out.put("recent", last);
    return out;
  }

  static long refusedCount() {
    return refused.get();
  }

  /** Whether the code running now is the app's: a class from the APK is on the stack. */
  static boolean fromApp() {
    return caller().app;
  }

  private static final class Caller {
    boolean app;
    boolean okhttp;
  }

  private static Caller caller() {
    Predicate<Class<?>> app = appCode;
    return WALKER.walk(
        frames -> {
          Caller caller = new Caller();
          frames.forEach(
              frame -> {
                Class<?> type = frame.getDeclaringClass();
                if (type.getName().startsWith("okhttp3.")) caller.okhttp = true;
                if (app == null || app.test(type)) caller.app = true;
              });
          return caller;
        });
  }

  /** {@link #cleartextHttpHost}'s answer while the bytes so far could still start a request. */
  static final String UNDECIDED = new String("undecided");

  /** How much of a connection's first bytes is looked at before it is taken for something else. */
  static final int HEAD_LIMIT = 8192;

  /**
   * The host a cleartext HTTP request starting with [b] is for; null when [b] does not start one;
   * {@link #UNDECIDED} when it is too short to tell. A request in origin form ({@code GET /path})
   * is for [socketHost], the name the client connected by, which is its URL's host (a {@code Host}
   * header the app set is not what Android checks); one in absolute form, through a proxy, is for
   * its URL's host. A {@code CONNECT} (a tunnel, for TLS) is not one.
   */
  static String cleartextHttpHost(byte[] b, int off, int len, String socketHost) {
    int n = Math.min(len, HEAD_LIMIT);
    int i = 0;
    while (i < n && b[off + i] >= 'A' && b[off + i] <= 'Z') i++;
    if (i > 16) return null;
    if (i == n) return n >= HEAD_LIMIT ? null : UNDECIDED;
    if (i == 0 || b[off + i] != ' ') return null;
    // Only a whole request line, ending in its HTTP version, is HTTP: another protocol's
    // command (Redis's inline "GET /session") can start the same way.
    int lineEnd = i;
    while (lineEnd < n && b[off + lineEnd] != '\n') lineEnd++;
    if (lineEnd == n) return n >= HEAD_LIMIT ? null : UNDECIDED;
    String line = new String(b, off, lineEnd, StandardCharsets.ISO_8859_1);
    if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
    int sp2 = line.lastIndexOf(' ');
    if (sp2 <= i) return null;
    String version = line.substring(sp2 + 1);
    if (!version.equals("HTTP/1.0") && !version.equals("HTTP/1.1") && !version.equals("HTTP/2.0")) {
      return null;
    }
    String method = line.substring(0, i);
    if (method.equals("CONNECT")) return null;
    String target = line.substring(i + 1, sp2);
    if (target.startsWith("/") || target.equals("*")) {
      return socketHost == null ? null : hostOf(socketHost);
    }
    if (!target.regionMatches(true, 0, "http://", 0, 7)) return null;
    int stop = 7;
    while (stop < target.length() && "/?#".indexOf(target.charAt(stop)) < 0) stop++;
    String authority = target.substring(7, stop);
    int at = authority.lastIndexOf('@');
    return hostOf(at >= 0 ? authority.substring(at + 1) : authority);
  }

  /** [authority] without its port: {@code example.com:8080} is {@code example.com}. */
  static String hostOf(String authority) {
    String a = authority.trim();
    if (a.startsWith("[")) {
      int close = a.indexOf(']');
      return (close > 0 ? a.substring(1, close) : a).toLowerCase(Locale.ROOT);
    }
    int colon = a.indexOf(':');
    if (colon >= 0 && a.indexOf(':', colon + 1) < 0) a = a.substring(0, colon);
    return a.toLowerCase(Locale.ROOT);
  }
}
