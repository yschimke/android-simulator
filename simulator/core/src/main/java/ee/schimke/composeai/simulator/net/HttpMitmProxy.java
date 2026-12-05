package ee.schimke.composeai.simulator.net;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * In-process loopback HTTP/1.1 and HTTPS {@code CONNECT} MITM proxy with mock and rewrite rules.
 *
 * <p>Kept in {@code ee.schimke.composeai.simulator.net} (not acquired by the Robolectric sandbox)
 * so both the launcher JVM and the sandboxed app share one instance. Integrates with {@link
 * NetworkGate}'s {@code ProxySelector} so any {@code java.net.Socket}-based client — OkHttp 3/4/5
 * (including R8-obfuscated builds), {@code HttpURLConnection}, Ktor, gRPC-OkHttp, and Cronet's
 * Java fallback — automatically routes through it when active.
 */
public final class HttpMitmProxy {

  /** {@code true} starts the MITM proxy at launch before app code runs ({@code --mitm}). */
  public static final String ENABLED_PROPERTY = "composeai.simulator.mitm";

  private static final int MAX_EXCHANGES = 500;
  private static final int MAX_BODY = 1 << 20;

  private static final ThreadLocal<Boolean> IN_UPSTREAM = ThreadLocal.withInitial(() -> Boolean.FALSE);

  private static final HttpRewriteRules RULES = new HttpRewriteRules();
  private static final ArrayDeque<InterceptedExchange> EXCHANGES = new ArrayDeque<>();
  private static final AtomicLong IDS = new AtomicLong();

  private static volatile HttpMitmProxy active;
  private static volatile Consumer<InterceptedExchange> listener;

  private final MitmCertificateAuthority ca;
  private final ServerSocket server;
  private final ExecutorService executor;
  private volatile boolean running;

  private HttpMitmProxy(MitmCertificateAuthority ca) throws IOException {
    this.ca = ca;
    this.server = new ServerSocket(0, 64, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
    this.executor =
        Executors.newCachedThreadPool(
            r -> {
              Thread t = new Thread(r, "simulator-mitm");
              t.setDaemon(true);
              return t;
            });
    this.running = true;
    Thread accept = new Thread(this::acceptLoop, "simulator-mitm-accept");
    accept.setDaemon(true);
    accept.start();
  }

  /** Starts the MITM proxy if {@value #ENABLED_PROPERTY} is {@code true}. */
  public static void startFromProperty() {
    if (Boolean.getBoolean(ENABLED_PROPERTY)) {
      try {
        start();
      } catch (IOException e) {
        System.err.println("android-simulator: failed to start MITM proxy: " + e);
      }
    }
  }

  /** Starts the loopback MITM proxy and installs its CA into the default JVM trust store. */
  public static synchronized HttpMitmProxy start() throws IOException {
    if (active != null && active.running) return active;
    MitmCertificateAuthority ca = new MitmCertificateAuthority();
    ca.installDefaultTrust();
    HttpMitmProxy proxy = new HttpMitmProxy(ca);
    active = proxy;
    return proxy;
  }

  /** Stops the MITM proxy and restores the default JVM trust store. */
  public static synchronized void stop() {
    HttpMitmProxy proxy = active;
    active = null;
    if (proxy == null) return;
    proxy.running = false;
    try {
      proxy.server.close();
    } catch (IOException ignored) {
      // Closing.
    }
    proxy.executor.shutdownNow();
    proxy.ca.restoreDefaultTrust();
  }

  public static boolean isRunning() {
    HttpMitmProxy p = active;
    return p != null && p.running;
  }

  public static int port() {
    HttpMitmProxy p = active;
    return p != null && p.running ? p.server.getLocalPort() : -1;
  }

  public static MitmCertificateAuthority certificateAuthority() {
    HttpMitmProxy p = active;
    return p == null ? null : p.ca;
  }

  public static HttpRewriteRules rules() {
    return RULES;
  }

  public static void setListener(Consumer<InterceptedExchange> l) {
    listener = l;
  }

  public static List<InterceptedExchange> exchanges() {
    synchronized (EXCHANGES) {
      return new ArrayList<>(EXCHANGES);
    }
  }

  public static void clearExchanges() {
    synchronized (EXCHANGES) {
      EXCHANGES.clear();
    }
  }

  /**
   * Called by {@link NetworkGate}'s {@code GatedProxySelector}: returns the loopback MITM proxy
   * for HTTP(S) URIs when active, or {@code null} to fall through to the delegate selector.
   */
  static Proxy proxyFor(URI uri) {
    HttpMitmProxy p = active;
    if (p == null || !p.running || Boolean.TRUE.equals(IN_UPSTREAM.get()) || uri == null) {
      return null;
    }
    String scheme = uri.getScheme();
    if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
      return null;
    }
    String host = uri.getHost();
    int port = uri.getPort();
    if (isMitmAddress(host, port, p.server.getLocalPort())) {
      return null;
    }
    // If offline or blocked and no mock rule exists for this host, let NetworkGate refuse it.
    if (NetworkGate.unreachable(host) && !RULES.hasMockForHost(host)) {
      return null;
    }
    return new Proxy(
        Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", p.server.getLocalPort()));
  }

  static boolean isMitmSocket(InetSocketAddress address) {
    HttpMitmProxy p = active;
    if (p == null || !p.running || address == null) return false;
    return address.getPort() == p.server.getLocalPort()
        && address.getAddress() != null
        && address.getAddress().isLoopbackAddress();
  }

  private static boolean isMitmAddress(String host, int port, int mitmPort) {
    if (port != mitmPort || host == null) return false;
    return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "::1".equals(host);
  }

  public static JSONObject statusJson() {
    JSONObject o = new JSONObject();
    try {
      o.put("running", isRunning());
      o.put("port", port() > 0 ? port() : JSONObject.NULL);
      o.put("rules", RULES.toJson());
      o.put("exchanges", exchanges().size());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return o;
  }

  public static JSONArray exchangesJson() {
    JSONArray arr = new JSONArray();
    for (InterceptedExchange e : exchanges()) arr.put(e.toJson());
    return arr;
  }

  private void acceptLoop() {
    while (running) {
      try {
        Socket client = server.accept();
        executor.execute(() -> handleClient(client));
      } catch (IOException e) {
        if (!running) break;
      }
    }
  }

  private void handleClient(Socket client) {
    try (Socket c = client) {
      c.setSoTimeout(30_000);
      BufferedInputStream in = new BufferedInputStream(c.getInputStream());
      OutputStream out = c.getOutputStream();

      String requestLine = readLine(in);
      if (requestLine == null || requestLine.isEmpty()) return;
      String[] parts = requestLine.split(" ");
      if (parts.length < 3) return;
      String method = parts[0];
      String target = parts[1];

      Map<String, String> headers = readHeaders(in);
      if ("CONNECT".equalsIgnoreCase(method)) {
        handleConnect(c, out, target);
      } else {
        handlePlainHttp(method, target, headers, in, out);
      }
    } catch (IOException ignored) {
      // Client closed or aborted.
    }
  }

  private void handleConnect(Socket rawClient, OutputStream rawOut, String authority)
      throws IOException {
    String host = authority;
    int port = 443;
    int colon = authority.lastIndexOf(':');
    if (colon > 0) {
      host = authority.substring(0, colon);
      port = Integer.parseInt(authority.substring(colon + 1));
    }
    rawOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
    rawOut.flush();

    SSLContext serverCtx = ca.serverSslContext(host);
    try (SSLSocket tlsClient =
        (SSLSocket)
            serverCtx
                .getSocketFactory()
                .createSocket(rawClient, host, port, true)) {
      tlsClient.setUseClientMode(false);
      tlsClient.startHandshake();
      BufferedInputStream tlsIn = new BufferedInputStream(tlsClient.getInputStream());
      OutputStream tlsOut = tlsClient.getOutputStream();

      String reqLine = readLine(tlsIn);
      if (reqLine == null || reqLine.isEmpty()) return;
      String[] parts = reqLine.split(" ");
      if (parts.length < 3) return;
      String method = parts[0];
      String path = parts[1];
      Map<String, String> reqHeaders = readHeaders(tlsIn);
      byte[] reqBody = readBody(tlsIn, reqHeaders);

      processHttpRequest("https", host, port, method, path, reqHeaders, reqBody, tlsOut);
    }
  }

  private void handlePlainHttp(
      String method,
      String target,
      Map<String, String> reqHeaders,
      BufferedInputStream in,
      OutputStream out)
      throws IOException {
    byte[] reqBody = readBody(in, reqHeaders);
    URI uri = URI.create(target);
    String host = uri.getHost();
    int port = uri.getPort() > 0 ? uri.getPort() : 80;
    String path = uri.getRawPath();
    if (path == null || path.isEmpty()) path = "/";
    if (uri.getRawQuery() != null) path = path + "?" + uri.getRawQuery();
    if (host == null) {
      String hostHeader = headerIgnoreCase(reqHeaders, "Host");
      if (hostHeader != null) {
        int colon = hostHeader.lastIndexOf(':');
        if (colon > 0) {
          host = hostHeader.substring(0, colon);
          port = Integer.parseInt(hostHeader.substring(colon + 1));
        } else {
          host = hostHeader;
        }
      }
    }
    processHttpRequest("http", host, port, method, path, reqHeaders, reqBody, out);
  }

  private void processHttpRequest(
      String scheme,
      String host,
      int port,
      String method,
      String path,
      Map<String, String> reqHeaders,
      byte[] reqBody,
      OutputStream clientOut)
      throws IOException {
    long startMs = HostClock.millis();
    boolean defaultPort =
        ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
    String url = scheme + "://" + host + (defaultPort ? "" : ":" + port) + path;

    HttpRewriteRules.Rule rule = RULES.match(method, host, path);
    if (rule != null && rule.mock != null) {
      rule.hits.incrementAndGet();
      HttpRewriteRules.MockSpec mock = rule.mock;
      Map<String, String> respHeaders = new LinkedHashMap<>(mock.headers);
      if (mock.contentType != null && headerIgnoreCase(respHeaders, "Content-Type") == null) {
        respHeaders.put("Content-Type", mock.contentType);
      }
      respHeaders.put("Content-Length", String.valueOf(mock.body.length));
      respHeaders.put("Connection", "close");
      writeHttpResponse(clientOut, mock.status, mock.reason, respHeaders, mock.body);
      recordExchange(
          method,
          url,
          mock.status,
          rule.id,
          "mock",
          reqBody,
          mock.body,
          HostClock.millis() - startMs,
          null);
      return;
    }

    Map<String, String> forwardHeaders = new LinkedHashMap<>(reqHeaders);
    removeHeaderIgnoreCase(forwardHeaders, "Proxy-Connection");
    forwardHeaders.put("Connection", "close");
    if (rule != null && rule.rewrite != null) {
      rule.hits.incrementAndGet();
      for (String rem : rule.rewrite.removeRequestHeaders) {
        removeHeaderIgnoreCase(forwardHeaders, rem);
      }
      for (Map.Entry<String, String> e : rule.rewrite.setRequestHeaders.entrySet()) {
        removeHeaderIgnoreCase(forwardHeaders, e.getKey());
        forwardHeaders.put(e.getKey(), e.getValue());
      }
    }

    UpstreamResponse upstream;
    try {
      upstream = forwardUpstream(scheme, host, port, method, path, forwardHeaders, reqBody);
    } catch (IOException e) {
      recordExchange(
          method,
          url,
          502,
          rule == null ? null : rule.id,
          rule == null ? "passthrough" : "rewrite",
          reqBody,
          new byte[0],
          HostClock.millis() - startMs,
          e.toString());
      writeHttpResponse(
          clientOut,
          502,
          "Bad Gateway",
          Map.of("Content-Type", "text/plain", "Connection", "close"),
          ("MITM upstream error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8));
      return;
    }

    int respStatus = upstream.status;
    String respReason = upstream.reason;
    Map<String, String> respHeaders = new LinkedHashMap<>(upstream.headers);
    byte[] respBody = upstream.body;

    if (rule != null && rule.rewrite != null) {
      HttpRewriteRules.RewriteSpec rw = rule.rewrite;
      if (rw.status != null) {
        respStatus = rw.status;
        respReason = HttpRewriteRules.defaultReason(respStatus);
      }
      for (String rem : rw.removeResponseHeaders) {
        removeHeaderIgnoreCase(respHeaders, rem);
      }
      for (Map.Entry<String, String> e : rw.setResponseHeaders.entrySet()) {
        removeHeaderIgnoreCase(respHeaders, e.getKey());
        respHeaders.put(e.getKey(), e.getValue());
      }
      if (rw.replaceBody != null || rw.jsonMerge != null || rw.bodyFind != null) {
        String enc = headerIgnoreCase(respHeaders, "Content-Encoding");
        byte[] decoded = "gzip".equalsIgnoreCase(enc) ? gunzip(respBody) : respBody;
        respBody = rw.applyToBody(decoded);
        removeHeaderIgnoreCase(respHeaders, "Content-Encoding");
      }
    }

    removeHeaderIgnoreCase(respHeaders, "Transfer-Encoding");
    removeHeaderIgnoreCase(respHeaders, "Content-Length");
    respHeaders.put("Content-Length", String.valueOf(respBody.length));
    respHeaders.put("Connection", "close");

    writeHttpResponse(clientOut, respStatus, respReason, respHeaders, respBody);
    recordExchange(
        method,
        url,
        respStatus,
        rule == null ? null : rule.id,
        rule == null ? "passthrough" : "rewrite",
        reqBody,
        respBody,
        HostClock.millis() - startMs,
        null);
  }

  private UpstreamResponse forwardUpstream(
      String scheme,
      String host,
      int port,
      String method,
      String path,
      Map<String, String> headers,
      byte[] body)
      throws IOException {
    IN_UPSTREAM.set(Boolean.TRUE);
    try {
      Socket raw = new Socket();
      raw.connect(new InetSocketAddress(host, port), 15_000);
      raw.setSoTimeout(30_000);
      Socket sock = raw;
      if ("https".equals(scheme)) {
        SSLSocket ssl =
            (SSLSocket)
                ca.clientSslContext().getSocketFactory().createSocket(raw, host, port, true);
        ssl.setUseClientMode(true);
        ssl.startHandshake();
        sock = ssl;
      }
      try (Socket s = sock) {
        OutputStream out = s.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        if (headerIgnoreCase(headers, "Host") == null) {
          sb.append("Host: ").append(host).append("\r\n");
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
          sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body.length > 0) out.write(body);
        out.flush();

        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
        String statusLine = readLine(in);
        if (statusLine == null) throw new EOFException("Empty upstream response");
        int sp1 = statusLine.indexOf(' ');
        int sp2 = sp1 > 0 ? statusLine.indexOf(' ', sp1 + 1) : -1;
        int status =
            sp1 > 0
                ? Integer.parseInt(
                    sp2 > 0 ? statusLine.substring(sp1 + 1, sp2) : statusLine.substring(sp1 + 1))
                : 200;
        String reason = sp2 > 0 ? statusLine.substring(sp2 + 1) : "";
        Map<String, String> respHeaders = readHeaders(in);
        byte[] respBody = "HEAD".equalsIgnoreCase(method) ? new byte[0] : readResponseBody(in, respHeaders);
        return new UpstreamResponse(status, reason, respHeaders, respBody);
      }
    } finally {
      IN_UPSTREAM.set(Boolean.FALSE);
    }
  }

  private static void writeHttpResponse(
      OutputStream out, int status, String reason, Map<String, String> headers, byte[] body)
      throws IOException {
    StringBuilder sb = new StringBuilder();
    sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
    for (Map.Entry<String, String> e : headers.entrySet()) {
      sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
    }
    sb.append("\r\n");
    out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    if (body.length > 0) out.write(body);
    out.flush();
  }

  private static void recordExchange(
      String method,
      String url,
      int status,
      String ruleId,
      String action,
      byte[] reqBody,
      byte[] respBody,
      long ms,
      String error) {
    InterceptedExchange ex =
        new InterceptedExchange(
            IDS.incrementAndGet(),
            method,
            url,
            status,
            ruleId,
            action,
            reqBody == null ? 0 : reqBody.length,
            respBody == null ? 0 : respBody.length,
            ms,
            error);
    synchronized (EXCHANGES) {
      EXCHANGES.addLast(ex);
      while (EXCHANGES.size() > MAX_EXCHANGES) EXCHANGES.removeFirst();
    }
    Consumer<InterceptedExchange> l = listener;
    if (l != null) l.accept(ex);
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int prev = -1;
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') {
        byte[] arr = buf.toByteArray();
        int len = prev == '\r' && arr.length > 0 ? arr.length - 1 : arr.length;
        return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
      }
      buf.write(b);
      prev = b;
    }
    return buf.size() == 0 ? null : buf.toString(StandardCharsets.ISO_8859_1);
  }

  private static Map<String, String> readHeaders(InputStream in) throws IOException {
    Map<String, String> map = new LinkedHashMap<>();
    String line;
    while ((line = readLine(in)) != null && !line.isEmpty()) {
      int colon = line.indexOf(':');
      if (colon > 0) {
        map.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
      }
    }
    return map;
  }

  private static byte[] readBody(InputStream in, Map<String, String> headers) throws IOException {
    String te = headerIgnoreCase(headers, "Transfer-Encoding");
    if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
      return readChunked(in);
    }
    String cl = headerIgnoreCase(headers, "Content-Length");
    if (cl == null) return new byte[0];
    int len = Math.min(Integer.parseInt(cl.trim()), MAX_BODY);
    return readExact(in, len);
  }

  private static byte[] readResponseBody(InputStream in, Map<String, String> headers)
      throws IOException {
    String te = headerIgnoreCase(headers, "Transfer-Encoding");
    if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
      return readChunked(in);
    }
    String cl = headerIgnoreCase(headers, "Content-Length");
    if (cl != null) {
      int len = Math.min(Integer.parseInt(cl.trim()), MAX_BODY);
      return readExact(in, len);
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    int n;
    while ((n = in.read(buf)) > 0 && out.size() < MAX_BODY) {
      out.write(buf, 0, Math.min(n, MAX_BODY - out.size()));
    }
    return out.toByteArray();
  }

  private static byte[] readExact(InputStream in, int len) throws IOException {
    byte[] buf = new byte[len];
    int off = 0;
    while (off < len) {
      int n = in.read(buf, off, len - off);
      if (n < 0) break;
      off += n;
    }
    if (off == len) return buf;
    byte[] trimmed = new byte[off];
    System.arraycopy(buf, 0, trimmed, 0, off);
    return trimmed;
  }

  private static byte[] readChunked(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    while (true) {
      String sizeLine = readLine(in);
      if (sizeLine == null) break;
      int semi = sizeLine.indexOf(';');
      String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
      if (hex.isEmpty()) continue;
      int size = Integer.parseInt(hex, 16);
      if (size == 0) {
        // Consume trailing headers until blank line.
        String trailer;
        while ((trailer = readLine(in)) != null && !trailer.isEmpty()) {}
        break;
      }
      byte[] chunk = readExact(in, size);
      if (out.size() < MAX_BODY) {
        out.write(chunk, 0, Math.min(chunk.length, MAX_BODY - out.size()));
      }
      readLine(in); // CRLF after chunk
    }
    return out.toByteArray();
  }

  private static byte[] gunzip(byte[] raw) throws IOException {
    try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(raw))) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = gzip.read(buf)) > 0 && out.size() < MAX_BODY) {
        out.write(buf, 0, Math.min(n, MAX_BODY - out.size()));
      }
      return out.toByteArray();
    }
  }

  private static String headerIgnoreCase(Map<String, String> headers, String name) {
    for (Map.Entry<String, String> e : headers.entrySet()) {
      if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
    }
    return null;
  }

  private static void removeHeaderIgnoreCase(Map<String, String> headers, String name) {
    headers.keySet().removeIf(k -> k.equalsIgnoreCase(name));
  }

  private record UpstreamResponse(
      int status, String reason, Map<String, String> headers, byte[] body) {}

  public record InterceptedExchange(
      long id,
      String method,
      String url,
      int status,
      String ruleId,
      String action,
      int requestBytes,
      int responseBytes,
      long ms,
      String error) {

    public JSONObject toJson() {
      JSONObject o = new JSONObject();
      try {
        o.put("id", id);
        o.put("method", method);
        o.put("url", url);
        o.put("code", status);
        o.put("action", action);
        if (ruleId != null) o.put("ruleId", ruleId);
        o.put("requestBytes", requestBytes);
        o.put("bytes", responseBytes);
        o.put("ms", ms);
        if (error != null) o.put("error", error);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return o;
    }
  }
}
