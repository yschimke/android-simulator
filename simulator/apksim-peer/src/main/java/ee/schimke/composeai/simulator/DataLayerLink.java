package ee.schimke.composeai.simulator;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * apksim's {@code DataLayerLink}: the same `sim-transport/1` framing (an int32 big-endian length,
 * then UTF-8 JSON) and API as `:simulator-core`'s, which the shared {@link DataLayer} calls, over
 * sockets ART has. A loopback port is an IPv4 socket opened with {@link Os#socket}, not {@code
 * java.net.Socket}, which libcore always opens as IPv6 and so fails on a host without IPv6; a Unix
 * socket is a {@link LocalSocket}, as {@code UnixDomainSocketAddress} is not in Android's libcore.
 *
 * <p>The app's process enforces StrictMode as a device does, and the Data Layer connects and sends
 * from whatever thread the app calls it on, the main thread included: connecting runs on a thread
 * of its own, and frames go out in order from one writer thread.
 */
public final class DataLayerLink {

  static final String HUB_PROPERTY = "composeai.simulator.datalayer.hub";
  static final String AGENT_PROPERTY = "composeai.simulator.datalayer.agent";
  static final String TIMEOUT_PROPERTY = "composeai.simulator.datalayer.requestTimeoutMs";
  static final String NODE_PROPERTY = "composeai.simulator.datalayer.node";
  static final String NAME_PROPERTY = "composeai.simulator.datalayer.name";

  /** The largest frame either side accepts, as `:simulator-core`'s. */
  static final int MAX_FRAME = 64 * 1024 * 1024;

  public static boolean enabled() {
    return System.getProperty(HUB_PROPERTY) != null || agent();
  }

  private static volatile boolean started;

  public static boolean started() {
    return started;
  }

  public static void markStarted() {
    started = true;
  }

  static boolean agent() {
    return Boolean.parseBoolean(System.getProperty(AGENT_PROPERTY));
  }

  private final Closeable socket;
  private final DataOutputStream out;

  private DataLayerLink(Closeable socket, OutputStream output) {
    this.socket = socket;
    this.out = new DataOutputStream(new BufferedOutputStream(output));
  }

  static boolean isSocketPath(String address) {
    return address.trim().startsWith("/");
  }

  static DataLayerLink connect(String address, Consumer<String> onFrame, Runnable onClose)
      throws IOException {
    DataLayerLink[] link = new DataLayerLink[1];
    IOException[] failure = new IOException[1];
    Thread connecting =
        new Thread(
            () -> {
              try {
                link[0] = connectHere(address, onFrame, onClose);
              } catch (IOException | RuntimeException e) {
                failure[0] = e instanceof IOException ? (IOException) e : new IOException(e);
              }
            },
            "simulator-datalayer-connect");
    connecting.start();
    try {
      connecting.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted connecting to the hub", e);
    }
    if (failure[0] != null) throw failure[0];
    return link[0];
  }

  private static DataLayerLink connectHere(
      String address, Consumer<String> onFrame, Runnable onClose) throws IOException {
    String trimmed = address.trim();
    if (!isSocketPath(trimmed)) return connect(Integer.parseInt(trimmed), onFrame, onClose);
    LocalSocket socket = new LocalSocket();
    try {
      socket.connect(new LocalSocketAddress(trimmed, LocalSocketAddress.Namespace.FILESYSTEM));
    } catch (IOException e) {
      socket.close();
      throw e;
    }
    return start(socket, socket.getInputStream(), socket.getOutputStream(), onFrame, onClose);
  }

  static DataLayerLink connect(int port, Consumer<String> onFrame, Runnable onClose)
      throws IOException {
    FileDescriptor fd;
    try {
      fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0);
    } catch (ErrnoException e) {
      throw new IOException("apksim peer: no IPv4 socket", e);
    }
    try {
      Os.connect(fd, InetAddress.getByName("127.0.0.1"), port);
      Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, OsConstants.TCP_NODELAY, 1);
    } catch (ErrnoException | java.net.SocketException e) {
      closeQuietly(fd);
      throw new IOException("apksim peer: cannot reach the hub on 127.0.0.1:" + port, e);
    }
    Closeable closer = () -> closeQuietly(fd);
    return start(closer, new FileInputStream(fd), new FileOutputStream(fd), onFrame, onClose);
  }

  private static void closeQuietly(FileDescriptor fd) {
    try {
      Os.close(fd);
    } catch (ErrnoException e) {
      // Closing anyway.
    }
  }

  private static DataLayerLink start(
      Closeable socket,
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

  private final java.util.concurrent.ExecutorService writer =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread thread = new Thread(r, "simulator-datalayer-send");
            thread.setDaemon(true);
            return thread;
          });

  /** Sends one frame from the writer thread; any thread, frames in the order sent. */
  void send(String frame) {
    byte[] bytes = frame.getBytes(StandardCharsets.UTF_8);
    writer.execute(
        () -> {
          try {
            out.writeInt(bytes.length);
            out.write(bytes);
            out.flush();
          } catch (IOException e) {
            System.err.println("datalayer: send failed: " + e);
          }
        });
  }

  void close() {
    writer.shutdown();
    try {
      socket.close();
    } catch (IOException e) {
      // Closing anyway.
    }
  }
}
