package ee.schimke.composeai.simulator.net;

import java.io.FileDescriptor;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketImpl;
import java.net.SocketOption;
import java.net.SocketOptions;
import java.util.Set;

/**
 * A client socket that asks {@link NetworkGate} before it connects, can be cut while open, and
 * shapes its streams (latency before each response, a throughput cap). Everything else is the
 * platform's own socket, reached by reflection: {@code SocketImpl}'s methods are protected.
 *
 * <p>Server sockets use it too, unshaped: a platform server socket refuses to accept into a socket
 * of this class, which is what an {@code SSLServerSocket} accepts into once {@link NetworkGate}
 * installs the client factory. A connection it accepts passes through as the platform's socket
 * would: the client end, when it is in this JVM, is the one gated.
 */
final class GatedSocketImpl extends SocketImpl {

  private static final Method CREATE_PLATFORM;
  private static final Method CREATE;
  private static final Method CONNECT_ADDRESS;
  private static final Method CONNECT_HOST;
  private static final Method CONNECT_INET;
  private static final Method BIND;
  private static final Method LISTEN;
  private static final Method ACCEPT;
  private static final Method INPUT;
  private static final Method OUTPUT;
  private static final Method AVAILABLE;
  private static final Method CLOSE;
  private static final Method SHUTDOWN_INPUT;
  private static final Method SHUTDOWN_OUTPUT;
  private static final Method URGENT;
  private static final Method SUPPORTS_URGENT;
  private static final Method INET_ADDRESS;
  private static final Method PORT;
  private static final Method LOCAL_PORT;
  private static final Method FILE_DESCRIPTOR;
  private static final Method SET_OPTION;
  private static final Method GET_OPTION;
  private static final Method SUPPORTED_OPTIONS;

  static {
    Method[] methods = new Method[23];
    try {
      Class<SocketImpl> c = SocketImpl.class;
      methods[0] = c.getDeclaredMethod("createPlatformSocketImpl", boolean.class);
      methods[1] = c.getDeclaredMethod("create", boolean.class);
      methods[2] = c.getDeclaredMethod("connect", SocketAddress.class, int.class);
      methods[3] = c.getDeclaredMethod("connect", String.class, int.class);
      methods[4] = c.getDeclaredMethod("connect", InetAddress.class, int.class);
      methods[5] = c.getDeclaredMethod("bind", InetAddress.class, int.class);
      methods[6] = c.getDeclaredMethod("listen", int.class);
      methods[7] = c.getDeclaredMethod("accept", SocketImpl.class);
      methods[8] = c.getDeclaredMethod("getInputStream");
      methods[9] = c.getDeclaredMethod("getOutputStream");
      methods[10] = c.getDeclaredMethod("available");
      methods[11] = c.getDeclaredMethod("close");
      methods[12] = c.getDeclaredMethod("shutdownInput");
      methods[13] = c.getDeclaredMethod("shutdownOutput");
      methods[14] = c.getDeclaredMethod("sendUrgentData", int.class);
      methods[15] = c.getDeclaredMethod("supportsUrgentData");
      methods[16] = c.getDeclaredMethod("getInetAddress");
      methods[17] = c.getDeclaredMethod("getPort");
      methods[18] = c.getDeclaredMethod("getLocalPort");
      methods[19] = c.getDeclaredMethod("getFileDescriptor");
      methods[20] = c.getDeclaredMethod("setOption", SocketOption.class, Object.class);
      methods[21] = c.getDeclaredMethod("getOption", SocketOption.class);
      methods[22] = c.getDeclaredMethod("supportedOptions");
      for (Method m : methods) m.setAccessible(true);
    } catch (ReflectiveOperationException | RuntimeException e) {
      // java.net is not opened to us: no socket gating.
      methods = new Method[23];
    }
    CREATE_PLATFORM = methods[0];
    CREATE = methods[1];
    CONNECT_ADDRESS = methods[2];
    CONNECT_HOST = methods[3];
    CONNECT_INET = methods[4];
    BIND = methods[5];
    LISTEN = methods[6];
    ACCEPT = methods[7];
    INPUT = methods[8];
    OUTPUT = methods[9];
    AVAILABLE = methods[10];
    CLOSE = methods[11];
    SHUTDOWN_INPUT = methods[12];
    SHUTDOWN_OUTPUT = methods[13];
    URGENT = methods[14];
    SUPPORTS_URGENT = methods[15];
    INET_ADDRESS = methods[16];
    PORT = methods[17];
    LOCAL_PORT = methods[18];
    FILE_DESCRIPTOR = methods[19];
    SET_OPTION = methods[20];
    GET_OPTION = methods[21];
    SUPPORTED_OPTIONS = methods[22];
  }

  static boolean supported() {
    if (SUPPORTED_OPTIONS == null) return false;
    try {
      platform();
      return true;
    } catch (RuntimeException e) {
      return false;
    }
  }

  static SocketImpl platform() {
    return platform(false);
  }

  /** The platform's socket: a listening one when [server]. */
  static SocketImpl platform(boolean server) {
    try {
      return (SocketImpl) CREATE_PLATFORM.invoke(null, server);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private final SocketImpl delegate;
  private volatile String host;
  private volatile InetSocketAddress remote;
  private volatile boolean cut;

  /** A server socket, or a connection one accepted: no gating, shaping or recording. */
  private volatile boolean passthrough;

  /** This socket in the network inspector's {@link SocketLog}; 0 when it was not recording. */
  private long logId;

  /** This connection in the running {@link PcapCapture}; null when none runs. */
  private PcapCapture.Flow flow;

  /** Set by a write, cleared by the read after it: that read waits out the latency first. */
  private volatile boolean awaitingResponse;

  /**
   * The bytes written so far while they could still start a cleartext HTTP request ({@link
   * CleartextGate}); null once that is decided.
   */
  private java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();

  GatedSocketImpl(SocketImpl delegate) {
    this.delegate = delegate;
  }

  /** A listening socket's: it and the connections it accepts are the platform's, unshaped. */
  static GatedSocketImpl server() {
    GatedSocketImpl server = new GatedSocketImpl(platform(true));
    server.passthrough = true;
    return server;
  }

  String host() {
    return host;
  }

  InetSocketAddress remote() {
    return remote;
  }

  /** Drops the connection, as a device does when its network goes. */
  void cut() {
    cut = true;
    PcapCapture.Flow captured = flow();
    if (captured != null) captured.closed(true);
    SocketLog.add(logId, SocketLog.Kind.CUT, null, null, null, 0, null);
    try {
      call(CLOSE);
    } catch (IOException e) {
      // Already closed.
    }
  }

  private Object call(Method method, Object... args) throws IOException {
    try {
      return method.invoke(delegate, args);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof IOException) throw (IOException) cause;
      if (cause instanceof RuntimeException) throw (RuntimeException) cause;
      if (cause instanceof Error) throw (Error) cause;
      throw new IOException(cause);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  private Object get(Method method) {
    try {
      return call(method);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  protected void create(boolean stream) throws IOException {
    call(CREATE, stream);
  }

  @Override
  protected void connect(String host, int port) throws IOException {
    connect(new InetSocketAddress(host, port), 0);
  }

  @Override
  protected void connect(InetAddress address, int port) throws IOException {
    connect(new InetSocketAddress(address, port), 0);
  }

  @Override
  protected void connect(SocketAddress address, int timeout) throws IOException {
    InetSocketAddress target =
        address instanceof InetSocketAddress ? (InetSocketAddress) address : null;
    String name = target == null ? null : target.getHostString();
    IOException refusal = NetworkGate.refusal(name, target);
    if (refusal != null) {
      NetworkGate.countRefusal();
      try {
        call(CLOSE);
      } catch (IOException ignored) {
        // Nothing was open.
      }
      throw refusal;
    }
    pause(NetworkGate.latencyMs());
    InetSocketAddress effective = NetworkGate.rewriteAddress(target);
    InetSocketAddress reaching = effective != null ? effective : target;
    logId = SocketLog.open();
    String to = reaching == null ? String.valueOf(address) : endpoint(reaching);
    SocketLog.add(logId, SocketLog.Kind.CONNECT_START, name, to, null, 0, null);
    try {
      call(CONNECT_ADDRESS, effective != null ? effective : address, timeout);
    } catch (IOException | RuntimeException e) {
      SocketLog.add(logId, SocketLog.Kind.CONNECT_FAILED, name, to, null, 0, String.valueOf(e));
      ee.schimke.composeai.simulator.errors.ErrorReport.network(
          "connect", (name != null && !to.startsWith(name) ? name + " (" + to + ")" : to) + ": " + e);
      throw e;
    }
    InetSocketAddress local = localAddress();
    SocketLog.add(
        logId, SocketLog.Kind.CONNECTED, name, to, local == null ? null : endpoint(local), 0, null);
    host = name;
    remote = effective != null ? effective : target;
    NetworkGate.opened(this);
    flow();
  }

  /** [address] as {@code host:port}, an IPv6 address in brackets. */
  private static String endpoint(InetSocketAddress address) {
    InetAddress ip = address.getAddress();
    String host = ip == null ? address.getHostString() : ip.getHostAddress();
    return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + address.getPort();
  }

  /** This connection's flow in the running capture, begun on first use; null when none runs. */
  private synchronized PcapCapture.Flow flow() {
    if (remote == null) return null;
    flow = PcapCapture.flow(flow, this::localAddress, remote, host);
    return flow;
  }

  private InetSocketAddress localAddress() {
    try {
      InetAddress bound =
          (InetAddress) ((SocketOptions) delegate).getOption(SocketOptions.SO_BINDADDR);
      return new InetSocketAddress(bound, getLocalPort());
    } catch (RuntimeException | java.net.SocketException e) {
      return null;
    }
  }

  @Override
  protected void bind(InetAddress host, int port) throws IOException {
    call(BIND, host, port);
  }

  @Override
  protected void listen(int backlog) throws IOException {
    call(LISTEN, backlog);
  }

  @Override
  protected void accept(SocketImpl s) throws IOException {
    if (s instanceof GatedSocketImpl) {
      GatedSocketImpl accepted = (GatedSocketImpl) s;
      accepted.passthrough = true;
      call(ACCEPT, accepted.delegate);
    } else {
      call(ACCEPT, s);
    }
  }

  @Override
  protected InputStream getInputStream() throws IOException {
    InputStream in = (InputStream) call(INPUT);
    if (passthrough) return in;
    return new FilterInputStream(in) {
      @Override
      public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        if (awaitingResponse) {
          awaitingResponse = false;
          pause(NetworkGate.latencyMs());
        }
        checkCut();
        int n = super.read(b, off, limit(len));
        if (n > 0) {
          PcapCapture.Flow captured = flow();
          if (captured != null) captured.received(b, off, n);
          SocketLog.add(logId, SocketLog.Kind.RECEIVED, null, null, null, n, null);
          throttle(n);
        }
        return n;
      }
    };
  }

  @Override
  protected OutputStream getOutputStream() throws IOException {
    OutputStream out = (OutputStream) call(OUTPUT);
    if (passthrough) return out;
    return new FilterOutputStream(out) {
      @Override
      public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        checkCut();
        if (head != null && len > 0) checkCleartext(b, off, len);
        int done = 0;
        while (done < len) {
          int chunk = limit(len - done);
          out.write(b, off + done, chunk);
          PcapCapture.Flow captured = flow();
          if (captured != null) captured.sent(b, off + done, chunk);
          SocketLog.add(logId, SocketLog.Kind.SENT, null, null, null, chunk, null);
          throttle(chunk);
          done += chunk;
        }
        awaitingResponse = true;
      }
    };
  }

  /**
   * Looks at the connection's first bytes until they show whether they start a cleartext HTTP
   * request, and refuses one the app's network security config forbids before it is sent.
   */
  private synchronized void checkCleartext(byte[] b, int off, int len) throws IOException {
    if (head == null) return;
    head.write(b, off, Math.min(len, CleartextGate.HEAD_LIMIT - head.size()));
    byte[] seen = head.toByteArray();
    String target = CleartextGate.cleartextHttpHost(seen, 0, seen.length, host);
    if (target == CleartextGate.UNDECIDED) return;
    head = null;
    // Through a proxy the request's host is not this socket's, and nor is its port.
    boolean direct = target != null && host != null && target.equals(CleartextGate.hostOf(host));
    IOException refusal = CleartextGate.refusal(target, direct && remote != null ? remote.getPort() : -1);
    if (refusal != null) {
      // Nothing more is sent: the request never completes, as on a device it never leaves.
      try {
        close();
      } catch (IOException ignored) {
        // Already closed.
      }
      throw refusal;
    }
  }

  private void checkCut() throws IOException {
    if (cut) {
      throw new java.net.SocketException("Software caused connection abort (network lost)");
    }
  }

  /** Under a cap, moves at most a tenth of a second's worth of bytes at a time. */
  private static int limit(int len) {
    long kbps = NetworkGate.kbps();
    if (kbps <= 0) return len;
    long perTenth = Math.max(1, kbps * 1000 / 8 / 10);
    return (int) Math.max(1, Math.min(len, perTenth));
  }

  private static void throttle(int bytes) {
    long kbps = NetworkGate.kbps();
    if (kbps > 0) pause(bytes * 8L / kbps);
  }

  private static void pause(long ms) {
    if (ms <= 0) return;
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  protected int available() throws IOException {
    return (Integer) call(AVAILABLE);
  }

  @Override
  protected void close() throws IOException {
    NetworkGate.closed(this);
    PcapCapture.Flow captured = flow();
    if (captured != null) captured.closed(false);
    SocketLog.add(logId, SocketLog.Kind.CLOSED, null, null, null, 0, null);
    call(CLOSE);
  }

  @Override
  protected void shutdownInput() throws IOException {
    call(SHUTDOWN_INPUT);
  }

  @Override
  protected void shutdownOutput() throws IOException {
    call(SHUTDOWN_OUTPUT);
  }

  @Override
  protected void sendUrgentData(int data) throws IOException {
    call(URGENT, data);
  }

  @Override
  protected boolean supportsUrgentData() {
    return (Boolean) get(SUPPORTS_URGENT);
  }

  @Override
  protected InetAddress getInetAddress() {
    return (InetAddress) get(INET_ADDRESS);
  }

  @Override
  protected int getPort() {
    return (Integer) get(PORT);
  }

  @Override
  protected int getLocalPort() {
    return (Integer) get(LOCAL_PORT);
  }

  @Override
  protected FileDescriptor getFileDescriptor() {
    return (FileDescriptor) get(FILE_DESCRIPTOR);
  }

  @Override
  protected <T> void setOption(SocketOption<T> name, T value) throws IOException {
    call(SET_OPTION, name, value);
  }

  @Override
  @SuppressWarnings("unchecked")
  protected <T> T getOption(SocketOption<T> name) throws IOException {
    return (T) call(GET_OPTION, name);
  }

  @Override
  @SuppressWarnings("unchecked")
  protected Set<SocketOption<?>> supportedOptions() {
    return (Set<SocketOption<?>>) get(SUPPORTED_OPTIONS);
  }

  @Override
  public void setOption(int optID, Object value) throws java.net.SocketException {
    ((SocketOptions) delegate).setOption(optID, value);
  }

  @Override
  public Object getOption(int optID) throws java.net.SocketException {
    return ((SocketOptions) delegate).getOption(optID);
  }
}
