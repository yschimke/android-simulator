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
 * #uriRefusal}), and {@link GatedSocketImpl} refuses a socket whose first bytes written are an
 * HTTP/1.x request line (or HTTP/2's cleartext preface), for the host its {@code Host} header (or
 * an absolute request target, through a proxy) names ({@link #refusal}): OkHttp's. A TLS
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

  /** {@code NetworkSecurityPolicy.isCleartextTrafficPermitted(host)}: true with no configuration. */
  public static boolean isCleartextTrafficPermitted(String host) {
    NetworkSecurityConfig c = config;
    return c == null || c.isCleartextTrafficPermitted(host);
  }

  /** {@code NetworkSecurityPolicy.isCleartextTrafficPermitted()}: true with no configuration. */
  public static boolean isCleartextTrafficPermitted() {
    NetworkSecurityConfig c = config;
    return c == null || c.isCleartextTrafficPermitted();
  }

  /**
   * The exception the first write [b] on a socket connected to [socketHost] fails with, or null
   * when it may go: null unless it is a cleartext HTTP request, from the app, to a host whose
   * configuration does not permit cleartext.
   */
  static IOException refusal(byte[] b, int off, int len, String socketHost) {
    NetworkSecurityConfig c = config;
    if (c == null || !enforce) return null;
    String host = cleartextHttpHost(b, off, len, socketHost);
    if (host == null || c.isCleartextTrafficPermitted(host)) return null;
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
    Caller caller = caller();
    if (!caller.app || caller.okhttp) return null;
    return refused(c, hostOf(host), caller);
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

  /**
   * The host a cleartext HTTP request in [b] is for, or null when [b] does not start one: the
   * absolute request target's host (a request through a proxy), else the {@code Host} header's,
   * else [socketHost]. A {@code CONNECT} (a tunnel, for TLS) is not one.
   */
  static String cleartextHttpHost(byte[] b, int off, int len, String socketHost) {
    int end = Math.min(len, 8192);
    String head = new String(b, off, end, StandardCharsets.ISO_8859_1);
    int lineEnd = head.indexOf("\r\n");
    String line = lineEnd < 0 ? head : head.substring(0, lineEnd);
    int sp1 = line.indexOf(' ');
    if (sp1 <= 0 || sp1 > 16) return null;
    String method = line.substring(0, sp1);
    for (int i = 0; i < method.length(); i++) {
      char ch = method.charAt(i);
      if (ch < 'A' || ch > 'Z') return null;
    }
    int sp2 = line.indexOf(' ', sp1 + 1);
    if (sp2 < 0) return null;
    String version = line.substring(sp2 + 1);
    if (!version.startsWith("HTTP/1.") && !version.equals("HTTP/2.0")) return null;
    if (method.equals("CONNECT")) return null;
    String target = line.substring(sp1 + 1, sp2);
    if (target.regionMatches(true, 0, "http://", 0, 7)) {
      int start = 7;
      int stop = start;
      while (stop < target.length() && "/?#".indexOf(target.charAt(stop)) < 0) stop++;
      String authority = target.substring(start, stop);
      int at = authority.lastIndexOf('@');
      return hostOf(at >= 0 ? authority.substring(at + 1) : authority);
    }
    if (lineEnd >= 0) {
      for (String header : head.substring(lineEnd + 2).split("\r\n")) {
        if (header.isEmpty()) break;
        int colon = header.indexOf(':');
        if (colon > 0 && header.substring(0, colon).trim().equalsIgnoreCase("host")) {
          return hostOf(header.substring(colon + 1).trim());
        }
      }
    }
    return socketHost == null ? null : socketHost.toLowerCase(Locale.ROOT);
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
