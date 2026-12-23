package ee.schimke.composeai.simulator.net;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the app's real traffic sees of the simulated network, JVM-wide: offline (no network, or one
 * without internet), connections fail as a device's do — a host name with {@code
 * UnknownHostException: Unable to resolve host "…": No address associated with hostname}, an
 * address with {@code ConnectException: … ENETUNREACH (Network is unreachable)} — and connections
 * already open are cut. Online, latency and a bandwidth cap can be added, and hosts blocked.
 *
 * <p>Three {@code java.net} seams, each installed once and passing traffic through untouched until
 * {@link #configure} says otherwise:
 *
 * <ul>
 *   <li>a {@link ProxySelector} that, while a host is unreachable, answers {@code DIRECT}: a host
 *       JVM behind an HTTP proxy would otherwise hand the name to the proxy, and never resolve it;
 *   <li>the JVM's {@code InetAddress} resolver (Java 18+), wrapped to fail lookups while offline,
 *       its cache cleared on each change;
 *   <li>a {@link java.net.SocketImplFactory} whose sockets wrap the platform's, to refuse a
 *       connect, close what is open, and shape the streams.
 * </ul>
 *
 * Clients on {@code java.net.Socket} and {@code ProxySelector} — OkHttp, {@code HttpURLConnection},
 * Ktor's OkHttp and Android engines — are covered; NIO channels (Ktor CIO, {@code
 * java.net.http.HttpClient}) and SOCKS proxies bypass the socket seam, and see only the resolver.
 *
 * <p>Pure {@code java.net}, and kept out of Robolectric's sandbox ({@code SimulatorSandbox} does
 * not acquire this package), so the launcher and the sandbox share one copy, and its clock is the
 * host's rather than the simulated one. Needs {@code --add-opens java.base/java.net}.
 */
public final class NetworkGate {

  private static volatile boolean internet = true;
  private static volatile long latencyMs;
  private static volatile long kbps;
  private static volatile List<String> blocked = Collections.emptyList();

  /** Refused for the whole run by the simulator's own stand-ins, whatever {@link #blocked} says. */
  private static volatile List<String> standIns = Collections.emptyList();

  private static volatile boolean lan = true;
  private static volatile Map<String, String> lanHosts = Collections.emptyMap();

  /**
   * The suffixes of names only the home network's own DNS (or mDNS) answers: {@code .local}
   * (mDNS, RFC 6762), {@code .home.arpa} (RFC 8375), and the {@code .lan} and {@code .internal}
   * that home routers hand out.
   */
  static final List<String> LAN_SUFFIXES = List.of(".local", ".home.arpa", ".lan", ".internal");

  private static boolean installed;
  private static final List<String> seams = new ArrayList<>();
  private static final Set<GatedSocketImpl> open =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
  private static final AtomicLong refused = new AtomicLong();
  private static final AtomicLong cut = new AtomicLong();

  /** Installs the seams; later calls do nothing. Returns the seams in place. */
  public static synchronized List<String> install() {
    if (installed) return seams;
    installed = true;
    ProxySelector.setDefault(new GatedProxySelector(ProxySelector.getDefault()));
    seams.add("proxySelector");
    if (Resolver.install()) seams.add("resolver");
    if (GatedSocketImpl.supported()) {
      try {
        Socket.setSocketImplFactory(() -> new GatedSocketImpl(GatedSocketImpl.platform()));
        seams.add("sockets");
      } catch (IOException e) {
        // Another factory is already set: leave it.
      }
      // With the client factory set, a platform server socket can no longer accept into the
      // sockets an SSLServerSocket makes (they are this factory's): server sockets made from now
      // on are the gate's too, and pass what they accept through unshaped.
      if (seams.contains("sockets")) {
        try {
          ServerSocket.setSocketFactory(GatedSocketImpl::server);
          seams.add("serverSockets");
        } catch (IOException e) {
          // Another factory is already set: leave it.
        }
      }
    }
    return seams;
  }

  /**
   * The traffic the simulated network allows. [internet] false refuses every connection that leaves
   * the machine; [latencyMs] delays each connect and each response; [kbps] caps each socket's
   * throughput both ways (0: no cap); [blockedHosts] are refused even online (a name, or {@code
   * *.suffix}).
   */
  public static synchronized Map<String, Object> configure(
      boolean internet, long latencyMs, long kbps, Collection<String> blockedHosts) {
    boolean cutOff = NetworkGate.internet && !internet;
    List<String> before = blocked;
    NetworkGate.internet = internet;
    NetworkGate.latencyMs = Math.max(0, latencyMs);
    NetworkGate.kbps = Math.max(0, kbps);
    List<String> hosts = new ArrayList<>();
    for (String host : blockedHosts) hosts.add(host.toLowerCase(Locale.ROOT));
    blocked = Collections.unmodifiableList(hosts);
    Resolver.clearCache();
    if (cutOff || !before.containsAll(hosts)) {
      List<GatedSocketImpl> sockets;
      synchronized (open) {
        sockets = new ArrayList<>(open);
      }
      for (GatedSocketImpl socket : sockets) {
        if (refusal(socket.host(), socket.remote()) != null) {
          socket.cut();
          cut.incrementAndGet();
        }
      }
    }
    return state();
  }

  /**
   * Refuses [hosts] (a name, or {@code *.suffix}) for the rest of the run: real backends the
   * simulator stands in for. Apart from {@link #configure}'s blocked hosts, which are the person's
   * and which each change of the network replaces. {@code host/path} refuses only the URLs under
   * that path, for a host with other services on it, and only {@code HttpURLConnection}'s: OkHttp
   * would retry without end on an exception from its proxy selection.
   */
  public static synchronized void refuseHosts(Collection<String> hosts) {
    Set<String> next = new LinkedHashSet<>(standIns);
    for (String host : hosts) next.add(host.toLowerCase(Locale.ROOT));
    standIns = List.copyOf(next);
    Resolver.clearCache();
  }

  private static final List<Runnable> lanLost = new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * Runs [listener] when the device leaves its home network: for connections this gate does not
   * see the destination of (the sandbox's proxy relay, whose tunnels end on its own loopback).
   */
  public static void onLanLost(Runnable listener) {
    lanLost.add(listener);
  }

  /** Whether [host] is a home network name: one {@code lanHosts} names, or a home suffix. */
  public static boolean isHomeName(String host) {
    return host != null && isLanName(host.toLowerCase(Locale.ROOT));
  }

  /**
   * Whether the device is on the home network ([onLan]: Wi-Fi, Ethernet, a VPN over Wi-Fi), and
   * the names only that network resolves ([hosts]: a name, or {@code *.suffix}, to the address its
   * DNS answers, or to null for the host's own resolver to answer). Off it (cellular, or a watch's
   * Bluetooth proxied through its phone), those names and every {@link #LAN_SUFFIXES} name fail to
   * resolve as on a device: {@code UnknownHostException: Unable to resolve host "…": No address
   * associated with hostname}. Addresses are still reachable: only the name does not resolve.
   */
  public static synchronized Map<String, Object> configureLan(
      boolean onLan, Map<String, String> hosts) {
    boolean leaving = lan && !onLan;
    lan = onLan;
    Map<String, String> next = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : hosts.entrySet()) {
      next.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
    }
    lanHosts = Collections.unmodifiableMap(next);
    Resolver.clearCache();
    if (leaving) {
      List<GatedSocketImpl> sockets;
      synchronized (open) {
        sockets = new ArrayList<>(open);
      }
      for (GatedSocketImpl socket : sockets) {
        if (refusal(socket.host(), socket.remote()) != null) {
          socket.cut();
          cut.incrementAndGet();
        }
      }
      for (Runnable listener : lanLost) listener.run();
    }
    return state();
  }

  public static Map<String, Object> state() {
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("internet", internet);
    state.put("lan", lan);
    state.put("lanHosts", new LinkedHashMap<>(lanHosts));
    state.put("latencyMs", latencyMs);
    state.put("kbps", kbps);
    state.put("blocked", new ArrayList<>(blocked));
    state.put("standIns", new ArrayList<>(standIns));
    state.put("seams", new ArrayList<>(seams));
    state.put("refused", refused.get());
    state.put("cut", cut.get());
    state.put("cleartextRefused", CleartextGate.refusedCount());
    return state;
  }

  static long latencyMs() {
    return latencyMs;
  }

  static long kbps() {
    return kbps;
  }

  static void opened(GatedSocketImpl socket) {
    open.add(socket);
  }

  static void closed(GatedSocketImpl socket) {
    open.remove(socket);
  }

  /**
   * Whether requests to the host alias go through the JVM's proxy rather than straight to {@code
   * 127.0.0.1}: in a sandbox ({@code android-simulator --desktop}), whose own loopback is not the
   * host's, the desktop shell's proxy takes them to the host's loopback at the ports allowed.
   */
  public static volatile boolean hostAliasViaProxy;

  /** Android Emulator (AVD) alias for the host loopback interface. */
  public static final String EMULATOR_HOST_ALIAS = "10.0.2.2";

  /** Whether [host] is the AVD host-loopback alias ({@code 10.0.2.2}). */
  public static boolean isEmulatorHostAlias(String host) {
    return EMULATOR_HOST_ALIAS.equals(host);
  }

  /**
   * Rewrites connections to the AVD host alias {@code 10.0.2.2} to {@code 127.0.0.1} so APKs built
   * for Android Emulators (for example calling {@code useEmulator("10.0.2.2", 8080)}) reach local
   * backends on the host directly.
   */
  static InetSocketAddress rewriteAddress(InetSocketAddress target) {
    if (target == null) return null;
    InetAddress ip = target.getAddress();
    boolean alias =
        isEmulatorHostAlias(target.getHostString())
            || (ip != null && isEmulatorHostAlias(ip.getHostAddress()));
    if (!alias) return target;
    return new InetSocketAddress(InetAddress.getLoopbackAddress(), target.getPort());
  }

  /** Whether a lookup or connection to [host] must fail now. */
  static boolean unreachable(String host) {
    if (host == null) return !internet;
    String name = host.toLowerCase(Locale.ROOT);
    if (isBlocked(name)) return true;
    if (isLanName(name)) return !lan;
    if (internet) return false;
    return !isLocalName(name) && !isEmulatorHostAlias(name);
  }

  static boolean isBlocked(String host) {
    if (host == null) return false;
    String name = host.toLowerCase(Locale.ROOT);
    return matches(name, blocked) || matches(name, standIns);
  }

  /** Whether [uri] is under a {@code host/path} of {@link #refuseHosts}. */
  static boolean isRefusedPath(URI uri) {
    if (uri.getHost() == null || uri.getPath() == null) return false;
    String at = uri.getHost().toLowerCase(Locale.ROOT) + uri.getPath();
    for (String rule : standIns) {
      if (rule.indexOf('/') >= 0 && at.startsWith(rule)) return true;
    }
    return false;
  }

  private static boolean matches(String name, List<String> rules) {
    for (String rule : rules) {
      if (rule.startsWith("*.")) {
        if (name.endsWith(rule.substring(1)) || name.equals(rule.substring(2))) return true;
      } else if (name.equals(rule)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether [host] is a name only the home network resolves: a configured LAN host (or one under a
   * configured {@code *.suffix}), or a {@link #LAN_SUFFIXES} name.
   */
  static boolean isLanName(String host) {
    if (host == null || isLiteral(host)) return false;
    String name = host.toLowerCase(Locale.ROOT);
    if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
    if (lanAddressRule(name) != null) return true;
    for (String suffix : LAN_SUFFIXES) {
      if (name.endsWith(suffix)) return true;
    }
    return false;
  }

  /** The configured LAN host rule [name] matches, or null. */
  private static String lanAddressRule(String name) {
    Map<String, String> hosts = lanHosts;
    if (hosts.containsKey(name)) return name;
    for (String rule : hosts.keySet()) {
      if (rule.startsWith("*.")
          && (name.endsWith(rule.substring(1)) || name.equals(rule.substring(2)))) {
        return rule;
      }
    }
    return null;
  }

  /**
   * The address the home network's DNS answers for [host], when it is a configured LAN host with
   * one and the device is on the home network; else null (the host's resolver answers).
   */
  static InetAddress lanAddress(String host) throws UnknownHostException {
    if (host == null || !lan) return null;
    String name = host.toLowerCase(Locale.ROOT);
    if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
    String rule = lanAddressRule(name);
    String address = rule == null ? null : lanHosts.get(rule);
    if (address == null) return null;
    InetAddress literal = InetAddress.getByName(address);
    return InetAddress.getByAddress(host, literal.getAddress());
  }

  /**
   * The address literal a home name [host] maps to on the home network ({@code lanHosts}), or null:
   * for the sandbox's proxy relay, which names the address to the host's proxy in its place.
   */
  public static String lanTarget(String host) {
    try {
      InetAddress address = lanAddress(host);
      return address == null ? null : address.getHostAddress();
    } catch (UnknownHostException e) {
      return null;
    }
  }

  /**
   * Resolves [host] through this gate's offline, blocked-host, and home-network rules, then {@link
   * InetAddress#getAllByName(String)}. Used by {@code SimulatorShadowDnsResolver} so {@code
   * DnsResolver.query} honors {@link NetworkGate} even on JVMs without the Java 18+ resolver seam.
   */
  public static InetAddress[] resolveAll(String host) throws UnknownHostException {
    if (unreachable(host)) {
      countRefusal();
      throw unknownHost(host);
    }
    InetAddress mapped = lanAddress(host);
    if (mapped != null) return new InetAddress[] {mapped};
    return InetAddress.getAllByName(host);
  }

  private static boolean isLocalName(String host) {
    return host.equals("localhost") || host.endsWith(".localhost");
  }

  /**
   * The exception a connect to [host] (the name it was looked up by, or a literal) at [address]
   * fails with now, or null when it may go ahead. Offline, the machine itself stays reachable,
   * except a configured proxy: through it, the host's traffic reaches the internet.
   */
  static IOException refusal(String host, InetSocketAddress address) {
    boolean literal = host == null || isLiteral(host);
    if (!literal && isBlocked(host)) return unknownHost(host);
    if (!literal && isLanName(host) && !lan) return unknownHost(host);
    InetAddress ip = address == null ? null : address.getAddress();
    if (ip != null && isBlocked(ip.getHostAddress())) return unreachable(ip, address.getPort());
    if (internet) return null;
    boolean local =
        (ip != null
                && (ip.isLoopbackAddress()
                    || ip.isAnyLocalAddress()
                    || isEmulatorHostAlias(ip.getHostAddress())))
            || isEmulatorHostAlias(host);
    if (local && !isProxy(address)) return null;
    if (!literal && !isLocalName(host.toLowerCase(Locale.ROOT))) return unknownHost(host);
    return unreachable(ip, address == null ? 0 : address.getPort());
  }

  static UnknownHostException unknownHost(String host) {
    return new UnknownHostException(
        "Unable to resolve host \"" + host + "\": No address associated with hostname");
  }

  private static ConnectException unreachable(InetAddress ip, int port) {
    return new ConnectException(
        "failed to connect to "
            + (ip == null ? "?" : "/" + ip.getHostAddress())
            + " (port "
            + port
            + ") after 0ms: connect failed: ENETUNREACH (Network is unreachable)");
  }

  static void countRefusal() {
    refused.incrementAndGet();
  }

  static boolean isLiteral(String host) {
    if (host.isEmpty()) return true;
    if (host.indexOf(':') >= 0) return true; // IPv6.
    for (int i = 0; i < host.length(); i++) {
      char c = host.charAt(i);
      if (c != '.' && (c < '0' || c > '9')) return false;
    }
    return true;
  }

  /** Whether [address] is a proxy the host JVM is configured with ({@code http.proxyHost}...). */
  private static boolean isProxy(InetSocketAddress address) {
    if (address == null) return false;
    for (String scheme : new String[] {"http", "https", "socks"}) {
      String host =
          System.getProperty(scheme.equals("socks") ? "socksProxyHost" : scheme + ".proxyHost");
      if (host == null || host.isEmpty()) continue;
      String portProperty = scheme.equals("socks") ? "socksProxyPort" : scheme + ".proxyPort";
      int port;
      try {
        port =
            Integer.parseInt(
                System.getProperty(portProperty, scheme.equals("socks") ? "1080" : "80"));
      } catch (NumberFormatException e) {
        continue;
      }
      if (port != address.getPort()) continue;
      if (host.equalsIgnoreCase(address.getHostString())) return true;
      InetAddress ip = address.getAddress();
      if (ip != null
          && (host.equals(ip.getHostAddress()) || isLocalName(host) && ip.isLoopbackAddress())) {
        return true;
      }
    }
    return false;
  }

  /** Throws [t], checked or not: {@code ProxySelector.select} declares no {@code IOException}. */
  @SuppressWarnings("unchecked")
  private static <T extends Throwable> T sneaky(Throwable t) throws T {
    throw (T) t;
  }

  /** Answers {@code DIRECT} for a host that is unreachable, so the client resolves it here. */
  private static final class GatedProxySelector extends ProxySelector {
    private final ProxySelector delegate;

    GatedProxySelector(ProxySelector delegate) {
      this.delegate = delegate;
    }

    @Override
    public List<java.net.Proxy> select(URI uri) {
      IOException cleartext = CleartextGate.uriRefusal(uri);
      if (cleartext != null) throw NetworkGate.<RuntimeException>sneaky(cleartext);
      if (isRefusedPath(uri) && !CleartextGate.fromOkHttp()) {
        countRefusal();
        throw NetworkGate.<RuntimeException>sneaky(unknownHost(uri.getHost()));
      }
      if (delegate == null
          || unreachable(uri.getHost())
          || (isLanName(uri.getHost()) && !hostAliasViaProxy)
          || (isEmulatorHostAlias(uri.getHost()) && !hostAliasViaProxy)) {
        return Collections.singletonList(java.net.Proxy.NO_PROXY);
      }
      return delegate.select(uri);
    }

    @Override
    public void connectFailed(URI uri, SocketAddress address, IOException e) {
      if (delegate != null) delegate.connectFailed(uri, address, e);
    }
  }

  /**
   * The JVM's {@code InetAddressResolver} (Java 18+), wrapped. Reached by reflection, since the
   * module compiles for Java 17 and the field is private.
   */
  private static final class Resolver {
    private static Field cache;
    private static Field expirySet;

    static boolean install() {
      try {
        Class<?> type = Class.forName("java.net.spi.InetAddressResolver");
        Method current = InetAddress.class.getDeclaredMethod("resolver");
        current.setAccessible(true);
        Object builtin = current.invoke(null);
        Method lookupByName =
            type.getMethod(
                "lookupByName",
                String.class,
                Class.forName("java.net.spi.InetAddressResolver$LookupPolicy"));
        Object wrapped =
            Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> {
                  if (method.equals(lookupByName)) {
                    String host = (String) args[0];
                    if (unreachable(host)) {
                      countRefusal();
                      throw unknownHost(host);
                    }
                    InetAddress mapped = lanAddress(host);
                    if (mapped != null) return java.util.stream.Stream.of(mapped);
                  }
                  try {
                    return method.invoke(builtin, args);
                  } catch (InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
        Field field = InetAddress.class.getDeclaredField("resolver");
        field.setAccessible(true);
        field.set(null, wrapped);
        cache = InetAddress.class.getDeclaredField("cache");
        cache.setAccessible(true);
        expirySet = InetAddress.class.getDeclaredField("expirySet");
        expirySet.setAccessible(true);
        return true;
      } catch (ReflectiveOperationException | RuntimeException e) {
        // Java 17, or java.net not opened: lookups go through untouched.
        return false;
      }
    }

    /** Forgets cached lookups, so a change applies to the next one. */
    static void clearCache() {
      try {
        if (cache != null) ((Map<?, ?>) cache.get(null)).clear();
        if (expirySet != null) ((Collection<?>) expirySet.get(null)).clear();
      } catch (ReflectiveOperationException e) {
        // Left to expire.
      }
    }
  }

  private NetworkGate() {}
}
