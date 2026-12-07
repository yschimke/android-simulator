package ee.schimke.composeai.simulator;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;

/**
 * The sandboxed simulator's way to the network ({@code android-simulator --desktop} under a
 * sandbox): the sandbox has a loopback interface of its own and no route out, and the desktop shell
 * serves an HTTP proxy on a Unix socket it binds in ({@value #PROPERTY}). This listens on a
 * loopback port, passes each connection through to that socket, and points the JVM's {@code
 * http.proxyHost} and {@code https.proxyHost} at itself, so the app's clients (OkHttp, {@code
 * HttpURLConnection}, Ktor's) reach the network through the shell, which decides which hosts they
 * may.
 *
 * <p>Started before the app's code: a client that read the proxy settings earlier would keep
 * whatever the JVM was started with.
 */
final class ProxyRelay {

  static final String PROPERTY = "composeai.simulator.proxySocket";

  /**
   * The loopback port to listen on, when the sandbox shares the host's loopback (macOS's Seatbelt)
   * and its profile allows that port alone; otherwise any free one.
   */
  static final String PORT_PROPERTY = "composeai.simulator.proxyPort";

  private ProxyRelay() {}

  /** Starts the relay when {@value #PROPERTY} names a socket; otherwise does nothing. */
  static void install() {
    String socket = System.getProperty(PROPERTY);
    if (socket == null || socket.isEmpty()) return;
    ServerSocket server;
    try {
      // IPv4's loopback, which the proxy settings below name: getLoopbackAddress() is ::1 when
      // the JVM prefers IPv6, and clients told 127.0.0.1 would find nothing listening.
      int fixed = Integer.getInteger(PORT_PROPERTY, 0);
      server = new ServerSocket(fixed, 50, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
    } catch (IOException e) {
      System.err.println("compose-preview: no network proxy relay: " + e);
      return;
    }
    String port = String.valueOf(server.getLocalPort());
    for (String scheme : new String[] {"http", "https"}) {
      System.setProperty(scheme + ".proxyHost", "127.0.0.1");
      System.setProperty(scheme + ".proxyPort", port);
    }
    // Everything but the sandbox's own loopback goes through the shell: the host's own exceptions
    // mean nothing in here. An app's server for itself on localhost stays in the sandbox; the
    // shell's proxy would refuse it anyway, as it refuses the host's loopback.
    System.setProperty("http.nonProxyHosts", "localhost|127.*|[::1]|0.0.0.0");
    // The emulator's host alias, 10.0.2.2, goes to the shell too: it reaches the host's loopback,
    // at the ports the person allowed (--allow-host-ports), and nothing else does.
    ee.schimke.composeai.simulator.net.NetworkGate.hostAliasViaProxy = true;
    System.clearProperty("socksProxyHost");
    Path path = Path.of(socket);
    Thread accept =
        new Thread(
            () -> {
              while (!server.isClosed()) {
                try {
                  Socket client = server.accept();
                  Thread pipe = new Thread(() -> relay(client, path), "proxy-relay");
                  pipe.setDaemon(true);
                  pipe.start();
                } catch (IOException e) {
                  return;
                }
              }
            },
            "proxy-relay-accept");
    accept.setDaemon(true);
    accept.start();
  }

  private static void relay(Socket client, Path socket) {
    try (Socket local = client;
        SocketChannel shell = SocketChannel.open(StandardProtocolFamily.UNIX)) {
      shell.connect(UnixDomainSocketAddress.of(socket));
      // Not Channels.newInputStream/newOutputStream: both hold the channel's blocking lock while
      // they block, so a read waiting for the server kept the client's next write from going out,
      // and a TLS handshake stalled.
      InputStream fromShell =
          new InputStream() {
            @Override
            public int read() throws IOException {
              byte[] one = new byte[1];
              return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
              return len == 0 ? 0 : shell.read(ByteBuffer.wrap(b, off, len));
            }
          };
      OutputStream toShell =
          new OutputStream() {
            @Override
            public void write(int b) throws IOException {
              write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
              ByteBuffer buffer = ByteBuffer.wrap(b, off, len);
              while (buffer.hasRemaining()) shell.write(buffer);
            }
          };
      Thread down =
          new Thread(
              () -> {
                try {
                  fromShell.transferTo(local.getOutputStream());
                } catch (IOException ignored) {
                  // Either side closed.
                } finally {
                  try {
                    local.shutdownOutput();
                  } catch (IOException ignored) {
                    // Already closed.
                  }
                }
              },
              "proxy-relay-down");
      down.setDaemon(true);
      down.start();
      try {
        InputStream fromClient = local.getInputStream();
        toShell.write(requestHead(fromClient));
        fromClient.transferTo(toShell);
      } catch (IOException ignored) {
        // Either side closed.
      }
      shell.shutdownOutput();
      down.join();
    } catch (IOException | InterruptedException e) {
      // The connection ends; the app sees it closed.
    }
  }

  /** The most of a request head the relay reads to rewrite its target. */
  private static final int MAX_HEAD = 16 * 1024;

  /**
   * The proxy request's first line, read from [in], its target rewritten: a home name the home
   * network maps ({@code lanHosts}) is named to the host's proxy by its address, which the host
   * can reach where it cannot resolve the name. Anything else passes as it came.
   */
  static byte[] requestHead(InputStream in) throws IOException {
    java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      line.write(b);
      if (b == '\n' || line.size() >= MAX_HEAD) break;
    }
    return rewriteRequestLine(line.toString(java.nio.charset.StandardCharsets.ISO_8859_1))
        .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
  }

  /** [line] (a request line, {@code CONNECT host:443 HTTP/1.1}) with a mapped home name replaced. */
  static String rewriteRequestLine(String line) {
    String[] parts = line.split(" ", 3);
    if (parts.length < 3) return line;
    String target = parts[1];
    int start;
    if (parts[0].equals("CONNECT")) {
      start = 0;
    } else {
      int scheme = target.indexOf("://");
      if (scheme < 0) return line;
      start = scheme + 3;
    }
    int end = start;
    while (end < target.length() && ":/?#".indexOf(target.charAt(end)) < 0) end++;
    String host = target.substring(start, end);
    String address = ee.schimke.composeai.simulator.net.NetworkGate.lanTarget(host);
    if (address == null) return line;
    if (address.indexOf(':') >= 0) address = "[" + address + "]";
    return parts[0] + " " + target.substring(0, start) + address + target.substring(end) + " "
        + parts[2];
  }
}
