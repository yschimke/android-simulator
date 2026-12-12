package ee.schimke.composeai.simulator;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * {@code --fake-services <set>}: canned answers for the services an app's engine calls on its own,
 * so a run neither waits on them nor sends them anything. {@code unity}: Unity's analytics ({@code
 * cdp.cloud.unity3d.com}) and remote settings ({@code config.uca.cloud.unity3d.com}), which every
 * Unity player with analytics on calls at start, answered {@code 200 {}} — an empty settings
 * object, and the events accepted. A Unity game started this way behaves as with the real answers
 * (Alto's Odyssey does: same scenes, same timing).
 *
 * <p>The answers come from an HTTP proxy on this JVM's loopback that both kinds of client go
 * through:
 *
 * <ul>
 *   <li>Java's ({@code http.proxyHost} / {@code https.proxyHost}, as {@link UpstreamProxy} sets
 *       them): OkHttp, {@code HttpURLConnection}, Ktor's engines;
 *   <li>native code's ({@code https_proxy} and the rest, set in this process's environment as
 *       {@code SoLoaderHost} loads the bionic route's libraries): Unity's {@code UnityWebRequest},
 *       which is libcurl inside {@code libunity.so}.
 * </ul>
 *
 * A request for one of the set's hosts is answered here, over TLS with a certificate for it that a
 * CA minted for this run signs ({@code keytool}, from this JVM's own {@code java.home}); the CA is
 * added to what the app trusts, as {@code --proxy-ca} adds one. Every other request goes on as it
 * would have: through the proxy the JVM had ({@code --http-proxy}, the sandbox's), else the one the
 * environment names, else straight out. Each distinct request answered is logged once.
 *
 * <p>Under a sandbox whose network is the shell's proxy, {@link ProxyRelay}'s port is the only one
 * the app may reach (Seatbelt allows that one alone): there the relay serves these answers itself
 * ({@link #serveRelayed}), native code is pointed at it, and no port of this proxy's own is opened.
 *
 * <p>Off the network (airplane mode, no internet) a request is refused here too, as the service
 * would be unreachable, and a connection kept alive from before answers no more.
 */
final class FakeServices {

  /** The set of services to answer: {@code unity}. */
  static final String PROPERTY = "composeai.simulator.fakeServices";

  /**
   * {@code http://127.0.0.1:<port>}, once the proxy is up: {@code SoLoaderHost} puts it in the
   * process's environment for native code.
   */
  static final String NATIVE_PROXY_PROPERTY = "composeai.simulator.nativeProxy";

  /** One canned answer: every request to [host] gets it. */
  record Answer(String host, String service, int status, String contentType, String body) {}

  /** The sets {@value #PROPERTY} names. */
  static final Map<String, List<Answer>> SETS =
      Map.of(
          "unity",
          List.of(
              new Answer(
                  "cdp.cloud.unity3d.com", "Unity Analytics events", 200, "application/json", "{}"),
              new Answer(
                  "config.uca.cloud.unity3d.com",
                  "Unity remote settings",
                  200,
                  "application/json",
                  "{}")));

  private static final String STORE_PASSWORD = "android-simulator";

  private FakeServices() {}

  /** The answers for [names] (comma-separated set names), by host. */
  static Map<String, Answer> answers(String names) {
    Map<String, Answer> out = new LinkedHashMap<>();
    for (String raw : names.split(",")) {
      String name = raw.trim().toLowerCase(Locale.ROOT);
      if (name.isEmpty()) continue;
      List<Answer> set = SETS.get(name);
      if (set == null) {
        throw new IllegalArgumentException(
            "unknown --fake-services " + raw.trim() + " (" + String.join(", ", SETS.keySet()) + ")");
      }
      for (Answer a : set) out.put(a.host(), a);
    }
    return out;
  }

  private static volatile Map<String, Answer> answers;
  private static volatile SSLContext tls;

  /** Whether {@link #prepare} readied an answer for [host]. */
  static boolean answersHost(String host) {
    Map<String, Answer> table = answers;
    return host != null && table != null && tls != null
        && table.containsKey(host.toLowerCase(Locale.ROOT));
  }

  /**
   * A request {@code ProxyRelay} read the first line of, [requestLine], for a host {@link
   * #answers(String)} says is answered here: under a sandbox, the relay's port is the only one the
   * app may reach, so the answers are served behind it rather than on a port of their own.
   */
  static void serveRelayed(Socket client, String requestLine) throws IOException {
    InputStream in = client.getInputStream();
    Head head = Head.read(in, requestLine.getBytes(StandardCharsets.ISO_8859_1));
    if (head == null) return;
    dispatch(client, in, client.getOutputStream(), head, answers, tls, null);
  }

  /**
   * Mints the run's CA and the certificate for the set's hosts, and adds the CA to {@link
   * UpstreamProxy#CA_PROPERTY}, before {@link UpstreamProxy#install} builds the trust store. Does
   * nothing unless {@value #PROPERTY} is set.
   */
  static void prepare() {
    String names = System.getProperty(PROPERTY, "").trim();
    if (names.isEmpty()) return;
    answers = answers(names);
    try {
      Path dir = Files.createTempDirectory("simulator-fake-services");
      dir.toFile().deleteOnExit();
      Path ca = mint(dir, answers.keySet());
      String cas = System.getProperty(UpstreamProxy.CA_PROPERTY, "").trim();
      System.setProperty(
          UpstreamProxy.CA_PROPERTY, cas.isEmpty() ? ca.toString() : cas + File.pathSeparator + ca);
      KeyStore store = KeyStore.getInstance("PKCS12");
      try (InputStream in = Files.newInputStream(dir.resolve("leaf.p12"))) {
        store.load(in, STORE_PASSWORD.toCharArray());
      }
      KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keys.init(store, STORE_PASSWORD.toCharArray());
      tls = SSLContext.getInstance("TLS");
      tls.init(keys.getKeyManagers(), null, null);
      for (File f : dir.toFile().listFiles()) f.deleteOnExit();
    } catch (Exception e) {
      answers = null;
      System.err.println("android-simulator: --fake-services: no certificate (" + e.getMessage() + ")");
    }
  }

  /**
   * Starts the proxy and points Java's and native code's proxy settings at it. After {@link
   * UpstreamProxy#install} and {@code ProxyRelay}: the proxy they set is where everything not
   * answered here goes. Returns what it did, for the log, or null.
   */
  static String start() {
    if (answers == null) return null;
    String relay = System.getProperty(ProxyRelay.PROPERTY, "");
    if (!relay.isEmpty() && !System.getProperty("https.proxyPort", "").isEmpty()) {
      // A sandbox's relay is the JVM's proxy already, on the only port its profile may allow:
      // it serves the answers itself (serveRelayed), and native code goes to it too.
      System.setProperty(
          NATIVE_PROXY_PROPERTY, "http://127.0.0.1:" + System.getProperty("https.proxyPort"));
      return "fake services for "
          + String.join(", ", answers.keySet())
          + ", behind the sandbox's proxy relay";
    }
    // Read before this proxy takes their place.
    Upstreams upstream = new Upstreams(Upstream.current("http"), Upstream.current("https"));
    ServerSocket server;
    try {
      server = new ServerSocket(0, 50, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
    } catch (IOException e) {
      System.err.println("android-simulator: --fake-services: no proxy (" + e + ")");
      return null;
    }
    String port = String.valueOf(server.getLocalPort());
    for (String scheme : new String[] {"http", "https"}) {
      System.setProperty(scheme + ".proxyHost", "127.0.0.1");
      System.setProperty(scheme + ".proxyPort", port);
    }
    String skip = System.getProperty("http.nonProxyHosts", "");
    if (!skip.contains("127.")) {
      System.setProperty(
          "http.nonProxyHosts", (skip.isEmpty() ? "" : skip + "|") + "localhost|127.*|[::1]");
    }
    System.setProperty(NATIVE_PROXY_PROPERTY, "http://127.0.0.1:" + port);
    Map<String, Answer> table = answers;
    SSLContext context = tls;
    Thread accept =
        new Thread(
            () -> {
              while (!server.isClosed()) {
                try {
                  Socket client = server.accept();
                  Thread t =
                      new Thread(
                          () -> handle(client, table, context, upstream), "fake-services");
                  t.setDaemon(true);
                  t.start();
                } catch (IOException e) {
                  return;
                }
              }
            },
            "fake-services-accept");
    accept.setDaemon(true);
    accept.start();
    return "fake services for "
        + String.join(", ", table.keySet())
        + ", the rest "
        + (upstream.https() == null
            ? "direct"
            : "via " + upstream.https().host() + ":" + upstream.https().port());
  }

  /** Where plain HTTP requests and CONNECT tunnels not answered here go, each. */
  record Upstreams(Upstream http, Upstream https) {}

  /** Where requests not answered here go: an HTTP proxy, or (null) straight out. */
  record Upstream(String host, int port, String authorization) {

    Upstream(String host, int port) {
      this(host, port, null);
    }

    /**
     * The JVM's own proxy setting for [scheme] ({@code http} or {@code https}), else the
     * environment's ({@code http_proxy} / {@code https_proxy}), else null: each scheme keeps its
     * own, as the JVM's clients would have used them.
     */
    static Upstream current(String scheme) {
      String host = System.getProperty(scheme + ".proxyHost", "").trim();
      if (!host.isEmpty()) {
        int port = scheme.equals("https") ? 443 : 80;
        return new Upstream(host, Integer.getInteger(scheme + ".proxyPort", port));
      }
      for (String name : new String[] {scheme + "_proxy", scheme.toUpperCase(Locale.ROOT) + "_PROXY"}) {
        Upstream u = parse(System.getenv(name));
        if (u != null) return u;
      }
      return null;
    }

    /** {@code http://host:port[/]} or {@code host:port}; null for anything else. */
    static Upstream parse(String value) {
      if (value == null || value.isBlank()) return null;
      String v = value.trim();
      if (!v.contains("://")) v = "http://" + v;
      try {
        URI uri = new URI(v);
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) return null;
        // An authenticated proxy's user and password: the client named this proxy, not that
        // one, so they are sent on its behalf (Basic, as libcurl sends a URL's credentials).
        // URI's own percent-decoding: a user-info '+' is a plus, not a form-encoded space.
        String user = uri.getUserInfo();
        String authorization =
            user == null || user.isEmpty()
                ? null
                : "Basic "
                    + java.util.Base64.getEncoder()
                        .encodeToString(user.getBytes(StandardCharsets.UTF_8));
        return new Upstream(uri.getHost(), uri.getPort() > 0 ? uri.getPort() : 80, authorization);
      } catch (Exception e) {
        return null;
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The proxy.

  private static final Set<String> logged = ConcurrentHashMap.newKeySet();

  private static void handle(
      Socket client, Map<String, Answer> table, SSLContext context, Upstreams upstream) {
    try (client) {
      InputStream in = client.getInputStream();
      OutputStream out = client.getOutputStream();
      Head head = Head.read(in);
      if (head == null) return;
      dispatch(client, in, out, head, table, context, upstream);
    } catch (IOException e) {
      // The client went away, or the far side did: as a proxy, nothing to report.
    }
  }

  /** Answers [head] if its host is in [table], else passes it on to [upstream]. */
  private static void dispatch(
      Socket client,
      InputStream in,
      OutputStream out,
      Head head,
      Map<String, Answer> table,
      SSLContext context,
      Upstreams upstream)
      throws IOException {
    if (!online()) {
      out.write(status(502, "Network is unreachable").getBytes(StandardCharsets.ISO_8859_1));
      return;
    }
    if (head.method.equals("CONNECT")) {
      String target = head.target;
      String host = hostOf(target);
      Answer answer = table.get(host);
      if (answer != null) {
        out.write(
            "HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        // Head.read took the CONNECT's bytes alone: the TLS handshake is still unread.
        SSLSocket tlsSocket =
            (SSLSocket) context.getSocketFactory().createSocket(client, null, true);
        tlsSocket.setUseClientMode(false);
        tlsSocket.startHandshake();
        serve(tlsSocket.getInputStream(), tlsSocket.getOutputStream(), "https", answer, null);
      } else {
        tunnel(client, in, out, head, target, upstream == null ? null : upstream.https());
      }
      return;
    }
    URI uri = URI.create(head.target);
    String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
    Answer answer = table.get(host);
    if (answer != null) {
      serve(in, out, "http", answer, head);
    } else {
      forward(client, in, out, head, uri, upstream == null ? null : upstream.http());
    }
  }

  private static boolean online() {
    Object internet = ee.schimke.composeai.simulator.net.NetworkGate.state().get("internet");
    return !Boolean.FALSE.equals(internet);
  }

  /** [target]'s host, lower-cased, from {@code host:port} or {@code [v6]:port}. */
  static String hostOf(String target) {
    String t = target.trim();
    if (t.startsWith("[")) return t.substring(1, Math.max(1, t.indexOf(']'))).toLowerCase(Locale.ROOT);
    int colon = t.lastIndexOf(':');
    return (colon < 0 ? t : t.substring(0, colon)).toLowerCase(Locale.ROOT);
  }

  /** Answers each request on a connection to [answer]'s host, until the client closes it. */
  static void serve(InputStream in, OutputStream out, String scheme, Answer answer, Head first)
      throws IOException {
    Head head = first;
    while (true) {
      if (head == null) head = Head.read(in);
      if (head == null) return;
      // A connection kept alive from before the device went offline answers no more.
      if (!online()) return;
      if ("100-continue".equalsIgnoreCase(head.header("expect"))) {
        out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
      }
      head.skipBody(in);
      String path = head.target.startsWith("/") ? head.target : URI.create(head.target).getRawPath();
      int q = path == null ? -1 : path.indexOf('?');
      String shown = path == null ? "/" : q < 0 ? path : path.substring(0, q);
      if (logged.add(head.method + " " + answer.host() + shown)) {
        System.err.println(
            "android-simulator: fake-services: "
                + head.method
                + " "
                + scheme
                + "://"
                + answer.host()
                + shown
                + " -> "
                + answer.status()
                + " ("
                + answer.service()
                + ")");
      }
      // Plain HTTP: the client's next request on this proxy connection may name another host, so
      // the connection ends with this answer and that request comes afresh. A CONNECT tunnel is
      // to this host alone, and stays open.
      boolean close = !scheme.equals("https") || "close".equalsIgnoreCase(head.header("connection"));
      byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
      boolean noBody = head.method.equals("HEAD") || answer.status() == 204;
      StringBuilder response =
          new StringBuilder("HTTP/1.1 " + answer.status() + " " + reason(answer.status()) + "\r\n");
      if (!noBody) {
        response.append("Content-Type: ").append(answer.contentType()).append("\r\n");
        response.append("Content-Length: ").append(body.length).append("\r\n");
      }
      response.append(close ? "Connection: close\r\n" : "Connection: keep-alive\r\n");
      response.append("\r\n");
      out.write(response.toString().getBytes(StandardCharsets.ISO_8859_1));
      if (!noBody) out.write(body);
      out.flush();
      if (close) return;
      head = null;
    }
  }

  private static String status(int code, String reason) {
    return "HTTP/1.1 " + code + " " + reason + "\r\nContent-Length: 0\r\n\r\n";
  }

  private static String reason(int code) {
    return switch (code) {
      case 200 -> "OK";
      case 204 -> "No Content";
      default -> "Status";
    };
  }

  /** A CONNECT for a host not answered here: on to [upstream], or straight to the host. */
  private static void tunnel(
      Socket client, InputStream in, OutputStream out, Head head, String target, Upstream upstream)
      throws IOException {
    Socket far = new Socket();
    if (upstream == null) {
      far.connect(socketAddress(target, 443), 30_000);
      out.write(
          "HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
    } else {
      far.connect(new InetSocketAddress(upstream.host, upstream.port), 30_000);
      far.getOutputStream().write(head.toProxy(upstream));
      far.getOutputStream().flush();
    }
    pipe(client, in, far);
  }

  /** A plain HTTP request for a host not answered here: on to [upstream], or to the host. */
  private static void forward(
      Socket client, InputStream in, OutputStream out, Head head, URI uri, Upstream upstream)
      throws IOException {
    Socket far = new Socket();
    if (upstream == null) {
      int port = uri.getPort() > 0 ? uri.getPort() : 80;
      far.connect(new InetSocketAddress(uri.getHost(), port), 30_000);
      far.getOutputStream().write(head.closing(head.originForm()));
    } else {
      far.connect(new InetSocketAddress(upstream.host, upstream.port), 30_000);
      far.getOutputStream().write(head.closing(head.toProxy(upstream)));
    }
    far.getOutputStream().flush();
    // One request, its connection then closed: a client may send its next request on a proxy
    // connection for another host, an answered one included, and this pipe would carry it on to
    // the first's. Closed, the client opens another, and that request is dispatched afresh.
    pipe(client, in, far);
  }

  private static InetSocketAddress socketAddress(String target, int defaultPort) {
    String host = hostOf(target);
    int colon = target.lastIndexOf(':');
    int port = defaultPort;
    if (colon > target.lastIndexOf(']')) {
      try {
        port = Integer.parseInt(target.substring(colon + 1).trim());
      } catch (NumberFormatException ignored) {
        // The default.
      }
    }
    return new InetSocketAddress(host, port);
  }

  /** Copies both ways until either side closes. */
  static void pipe(Socket client, InputStream clientIn, Socket far) throws IOException {
    try (far) {
      InputStream farIn = far.getInputStream();
      OutputStream farOut = far.getOutputStream();
      Thread up =
          new Thread(
              () -> {
                try {
                  clientIn.transferTo(farOut);
                } catch (IOException ignored) {
                  // Closed.
                } finally {
                  try {
                    far.shutdownOutput();
                  } catch (IOException ignored) {
                    // Closed.
                  }
                }
              },
              "fake-services-pipe");
      up.setDaemon(true);
      up.start();
      try {
        farIn.transferTo(client.getOutputStream());
      } catch (IOException ignored) {
        // Closed.
      }
      // The far side is done: tell the client now. A response that ends with its connection
      // waits on this, and the client's half may stay open until it sees it.
      try {
        client.shutdownOutput();
      } catch (IOException ignored) {
        // Closed.
      }
      try {
        up.join(TimeUnit.SECONDS.toMillis(5));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** A request's head: its request line and headers, and the bytes they came as. */
  static final class Head {
    final String method;
    final String target;
    final String version;
    final Map<String, String> headers;
    final byte[] raw;

    private Head(String method, String target, String version, Map<String, String> headers, byte[] raw) {
      this.method = method;
      this.target = target;
      this.version = version;
      this.headers = headers;
      this.raw = raw;
    }

    String header(String name) {
      return headers.get(name.toLowerCase(Locale.ROOT));
    }

    /** Reads up to the blank line; null at a clean end of stream. */
    static Head read(InputStream in) throws IOException {
      return read(in, new byte[0]);
    }

    /** As {@link #read(InputStream)}, [prefix] being bytes of the head already read. */
    static Head read(InputStream in, byte[] prefix) throws IOException {
      // A byte at a time, so nothing past the head is taken from the socket: after a CONNECT,
      // what follows is the client's TLS handshake.
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      int last4 = 0;
      for (byte b : prefix) {
        bytes.write(b);
        last4 = (last4 << 8) | (b & 0xFF);
      }
      while (last4 != 0x0d0a0d0a) {
        int b = in.read();
        if (b < 0) {
          if (bytes.size() == 0) return null;
          throw new EOFException("request head cut short");
        }
        bytes.write(b);
        if (bytes.size() > 64 * 1024) throw new IOException("request head too long");
        last4 = (last4 << 8) | b;
      }
      byte[] raw = bytes.toByteArray();
      String[] lines = new String(raw, StandardCharsets.ISO_8859_1).split("\r\n");
      String[] request = lines[0].split(" ", 3);
      if (request.length < 3) throw new IOException("not an HTTP request: " + lines[0]);
      Map<String, String> headers = new LinkedHashMap<>();
      for (int i = 1; i < lines.length; i++) {
        int colon = lines[i].indexOf(':');
        if (colon > 0) {
          headers.put(
              lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
              lines[i].substring(colon + 1).trim());
        }
      }
      return new Head(request[0].toUpperCase(Locale.ROOT), request[1], request[2], headers, raw);
    }

    /** Reads and drops the request's body: by its length, or chunk by chunk. */
    void skipBody(InputStream in) throws IOException {
      String encoding = header("transfer-encoding");
      if (encoding != null && encoding.toLowerCase(Locale.ROOT).contains("chunked")) {
        while (true) {
          String line = line(in);
          int semi = line.indexOf(';');
          long size = Long.parseLong((semi < 0 ? line : line.substring(0, semi)).trim(), 16);
          if (size == 0) {
            // Trailers, to the blank line.
            while (!line(in).isEmpty()) {}
            return;
          }
          skip(in, size);
          line(in);
        }
      }
      String length = header("content-length");
      if (length != null) skip(in, Long.parseLong(length.trim()));
    }

    /**
     * The head for [upstream]: as it came, with the proxy's own credentials added when it has some
     * and the client sent none (the client was told of this proxy, not that one).
     */
    byte[] toProxy(Upstream upstream) {
      if (upstream.authorization() == null || header("proxy-authorization") != null) return raw;
      String text = new String(raw, StandardCharsets.ISO_8859_1);
      String head = text.substring(0, text.length() - 2);
      return (head + "Proxy-Authorization: " + upstream.authorization() + "\r\n\r\n")
          .getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * [head] (this head, rewritten) asking that the connection close after its answer: {@code
     * Connection: close}, in place of any {@code Connection} or {@code Proxy-Connection}.
     */
    byte[] closing(byte[] head) {
      String[] lines = new String(head, StandardCharsets.ISO_8859_1).split("\r\n");
      StringBuilder out = new StringBuilder(lines[0]).append("\r\n");
      for (int i = 1; i < lines.length; i++) {
        String name = lines[i].contains(":") ? lines[i].substring(0, lines[i].indexOf(':')).trim() : "";
        if (lines[i].isEmpty()
            || name.equalsIgnoreCase("connection")
            || name.equalsIgnoreCase("proxy-connection")) {
          continue;
        }
        out.append(lines[i]).append("\r\n");
      }
      out.append("Connection: close\r\n\r\n");
      return out.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** The head with its request line in origin form, for the host itself. */
    byte[] originForm() {
      URI uri = URI.create(target);
      String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
      if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
      String text = new String(raw, StandardCharsets.ISO_8859_1);
      int end = text.indexOf("\r\n");
      return (method + " " + path + " " + version + text.substring(end))
          .getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String line(InputStream in) throws IOException {
      StringBuilder s = new StringBuilder();
      while (true) {
        int b = in.read();
        if (b < 0) throw new EOFException("chunked body cut short");
        if (b == '\n') break;
        if (b != '\r') s.append((char) b);
      }
      return s.toString();
    }

    private static void skip(InputStream in, long n) throws IOException {
      long left = n;
      byte[] buffer = new byte[8192];
      while (left > 0) {
        int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
        if (read < 0) throw new EOFException("body cut short");
        left -= read;
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The certificates.

  /**
   * Writes {@code ca.pem}, a CA minted for this run, and {@code leaf.p12}, a key and certificate
   * for [hosts] it signs, into [dir], with this JVM's {@code keytool}. Returns the CA's path.
   */
  static Path mint(Path dir, Set<String> hosts) throws IOException, InterruptedException {
    String exe = System.getProperty("os.name", "").startsWith("Windows") ? ".exe" : "";
    String keytool = new File(System.getProperty("java.home"), "bin/keytool" + exe).getPath();
    String ca = dir.resolve("ca.p12").toString();
    String leaf = dir.resolve("leaf.p12").toString();
    String csr = dir.resolve("leaf.csr").toString();
    String crt = dir.resolve("leaf.crt").toString();
    Path caPem = dir.resolve("ca.pem");
    List<String> store = List.of("-storetype", "PKCS12", "-storepass", STORE_PASSWORD);
    List<String> key = List.of("-keyalg", "RSA", "-keysize", "2048", "-validity", "30");
    List<String> san = new ArrayList<>();
    for (String h : hosts) san.add("dns:" + h);
    run(dir, keytool, cat(List.of("-genkeypair", "-keystore", ca, "-alias", "ca"), store, key,
        List.of("-dname", "CN=android-simulator fake services CA", "-ext", "bc:c")));
    run(dir, keytool, cat(List.of("-genkeypair", "-keystore", leaf, "-alias", "leaf"), store, key,
        List.of("-dname", "CN=" + hosts.iterator().next())));
    run(dir, keytool, cat(List.of("-certreq", "-keystore", leaf, "-alias", "leaf", "-file", csr), store));
    run(dir, keytool, cat(List.of("-gencert", "-keystore", ca, "-alias", "ca", "-infile", csr,
        "-outfile", crt, "-rfc", "-validity", "30", "-ext", "SAN=" + String.join(",", san),
        "-ext", "eku=serverAuth"), store));
    run(dir, keytool, cat(List.of("-exportcert", "-keystore", ca, "-alias", "ca", "-rfc",
        "-file", caPem.toString()), store));
    Path chain = dir.resolve("chain.pem");
    Files.writeString(chain, Files.readString(Path.of(crt)) + Files.readString(caPem));
    run(dir, keytool, cat(List.of("-importcert", "-keystore", leaf, "-alias", "leaf", "-file",
        chain.toString(), "-noprompt"), store));
    return caPem;
  }

  @SafeVarargs
  private static List<String> cat(List<String>... parts) {
    List<String> out = new ArrayList<>();
    for (List<String> p : parts) out.addAll(p);
    return out;
  }

  private static void run(Path dir, String keytool, List<String> args)
      throws IOException, InterruptedException {
    List<String> command = new ArrayList<>();
    command.add(keytool);
    command.addAll(args);
    ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
    // The person's JAVA_TOOL_OPTIONS (a proxy, a trust store) mean nothing to keytool here, and
    // their "Picked up" lines would only clutter a failure.
    builder.environment().remove("JAVA_TOOL_OPTIONS");
    builder.environment().remove("_JAVA_OPTIONS");
    builder.environment().remove("JDK_JAVA_OPTIONS");
    builder.directory(dir.toFile());
    Process process = builder.start();
    byte[] output = process.getInputStream().readAllBytes();
    if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
      process.destroyForcibly();
      throw new IOException(
          "keytool " + args.get(0) + ": " + new String(output, StandardCharsets.UTF_8).trim());
    }
  }
}
