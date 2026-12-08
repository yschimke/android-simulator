package ee.schimke.composeai.simulator;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * The paired simulator's wire to the CLI's data layer hub: frames of one JSON object each, as a
 * big-endian length and that many UTF-8 bytes, both ways. The hub relays every frame to the other
 * simulators; {@link DataLayer} says what a frame means. No Play services types here, so the link
 * is plain JVM code that never touches the app's classes.
 */
public final class DataLayerLink {

  /**
   * The CLI's hub, set only for a paired launch: its localhost port, or the absolute path of its
   * Unix socket, which is how a sandboxed simulator (a network namespace of its own) reaches it.
   */
  static final String HUB_PROPERTY = "composeai.simulator.datalayer.hub";
  /**
   * Set (to {@code true}) for {@code launch --data-layer agent}: no hub and no second simulator;
   * the control channel plays every peer ({@link DataLayer#agentCommand}).
   */
  static final String AGENT_PROPERTY = "composeai.simulator.datalayer.agent";

  /** How long an app's {@code sendRequest} waits for an answer, in ms; 0 waits forever. */
  static final String TIMEOUT_PROPERTY = "composeai.simulator.datalayer.requestTimeoutMs";

  /** This node's id, as {@code Node.getId()} reports it to both apps. */
  static final String NODE_PROPERTY = "composeai.simulator.datalayer.node";
  /** This node's display name. */
  static final String NAME_PROPERTY = "composeai.simulator.datalayer.name";

  /**
   * Whether this launch simulates the Data Layer: paired, or with the agent as the peer. Here
   * rather than on {@link DataLayer}, which names the app's Play services classes and so cannot be
   * loaded outside the sandbox ({@link SimulatorSandbox} asks).
   */
  public static boolean enabled() {
    return System.getProperty(HUB_PROPERTY) != null || agent();
  }

  private static volatile boolean started;

  /**
   * Whether this simulator's {@code DataLayer} node exists: the app has Play services' Wearable
   * classes, paired or not. Here, free of Play services types, for code loaded outside the sandbox.
   */
  public static boolean started() {
    return started;
  }

  /** {@code DataLayer}'s word that its node exists. */
  public static void markStarted() {
    started = true;
  }

  /** Whether the control channel, not another simulator, is the peer. */
  static boolean agent() {
    return Boolean.parseBoolean(System.getProperty(AGENT_PROPERTY));
  }

  /** The largest frame either side accepts: a data item with its assets, base64-encoded. */
  static final int MAX_FRAME = 64 * 1024 * 1024;

  private final java.io.Closeable socket;
  private final DataOutputStream out;

  private DataLayerLink(java.io.Closeable socket, OutputStream output) {
    this.socket = socket;
    this.out = new DataOutputStream(new BufferedOutputStream(output));
  }

  /** Whether [address] names a Unix socket (an absolute path) rather than a localhost port. */
  static boolean isSocketPath(String address) {
    return address.trim().startsWith("/");
  }

  /**
   * Connects to the hub at [address] (a localhost port, or a Unix socket's absolute path) and
   * starts a daemon thread handing each frame that arrives to [onFrame], then [onClose] once the
   * hub goes away.
   */
  static DataLayerLink connect(String address, Consumer<String> onFrame, Runnable onClose)
      throws IOException {
    String trimmed = address.trim();
    if (!isSocketPath(trimmed)) return connect(Integer.parseInt(trimmed), onFrame, onClose);
    SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
    try {
      channel.connect(UnixDomainSocketAddress.of(Path.of(trimmed)));
    } catch (IOException e) {
      channel.close();
      throw e;
    }
    return start(channel, input(channel), output(channel), onFrame, onClose);
  }

  /** Connects to the hub on localhost [port]; see {@link #connect(String, Consumer, Runnable)}. */
  static DataLayerLink connect(int port, Consumer<String> onFrame, Runnable onClose)
      throws IOException {
    Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
    socket.setTcpNoDelay(true);
    return start(socket, socket.getInputStream(), socket.getOutputStream(), onFrame, onClose);
  }

  private static DataLayerLink start(
      java.io.Closeable socket,
      InputStream input,
      OutputStream output,
      Consumer<String> onFrame,
      Runnable onClose) {
    DataLayerLink link = new DataLayerLink(socket, output);
    Thread reader =
        new Thread(
            () -> {
              try (DataInputStream in = new DataInputStream(new BufferedInputStream(input))) {
                while (true) {
                  int length = in.readInt();
                  if (length < 0 || length > MAX_FRAME) {
                    throw new IOException("bad data layer frame length " + length);
                  }
                  byte[] bytes = new byte[length];
                  in.readFully(bytes);
                  onFrame.accept(new String(bytes, StandardCharsets.UTF_8));
                }
              } catch (EOFException e) {
                // The hub closed: the pairing is over.
              } catch (IOException e) {
                System.err.println("datalayer: link failed: " + e);
              } finally {
                onClose.run();
              }
            },
            "simulator-datalayer");
    reader.setDaemon(true);
    reader.start();
    return link;
  }

  /**
   * A channel's input, read by one thread while another writes. Not {@code Channels.newInputStream}
   * and {@code newOutputStream}: both hold a selectable channel's blocking lock while they block,
   * so a reader waiting for the next frame would keep the writer from sending.
   */
  private static InputStream input(SocketChannel channel) {
    return new InputStream() {
      @Override
      public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        return channel.read(ByteBuffer.wrap(b, off, len));
      }
    };
  }

  /** A channel's output; see {@link #input}. */
  private static OutputStream output(SocketChannel channel) {
    return new OutputStream() {
      @Override
      public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(b, off, len);
        while (buffer.hasRemaining()) channel.write(buffer);
      }
    };
  }

  /** Sends one frame; any thread. A frame the hub can no longer take is dropped and logged. */
  synchronized void send(String frame) {
    byte[] bytes = frame.getBytes(StandardCharsets.UTF_8);
    try {
      out.writeInt(bytes.length);
      out.write(bytes);
      out.flush();
    } catch (IOException e) {
      System.err.println("datalayer: send failed: " + e);
    }
  }

  void close() {
    try {
      socket.close();
    } catch (IOException e) {
      // Closing anyway.
    }
  }
}
