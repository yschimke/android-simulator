package ee.schimke.composeai.simulator;

import android.net.LocalSocketAddress;
import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device's local sockets ({@code LocalServerSocket}, {@code LocalSocket}), each name a Unix
 * domain socket of the host's in a directory only this user can enter: an abstract name is the
 * device's there, and would be the whole host's as one of Linux's.
 *
 * <p>The adb device asks for a name's file ({@code localSocket} command) to forward {@code
 * localabstract:<name>} to a server in the simulator, or to listen where one connects to ({@code
 * adb reverse}).
 */
public final class LocalSockets {

  private LocalSockets() {}

  /** Where each name bound now is listened for. */
  private static final Map<String, Path> BOUND = new ConcurrentHashMap<>();

  /** The open sockets whose descriptor was asked for, which {@code Os.write} is given. */
  private static final Map<FileDescriptor, SocketChannel> DESCRIPTORS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final AtomicLong IDS = new AtomicLong();
  private static Path directory;

  /** The {@code localSocket} command. */
  static JSONObject command(JSONObject c) throws JSONException {
    String op = c.getString("op");
    String name = c.getString("name");
    switch (op) {
      case "find":
        {
          Path path = BOUND.get(name);
          return new Protocol.Json().put("path", path == null ? null : path.toString()).object();
        }
      case "reserve":
        {
          Path path = newPath();
          if (BOUND.putIfAbsent(name, path) != null) {
            throw new IllegalArgumentException("Address already in use: " + name);
          }
          return new Protocol.Json().put("path", path.toString()).object();
        }
      case "release":
        return new Protocol.Json().put("released", BOUND.remove(name) != null).object();
      default:
        throw new IllegalArgumentException("localSocket op is find, reserve or release, not " + op);
    }
  }

  private static synchronized Path newPath() {
    try {
      if (directory == null) {
        directory = Files.createTempDirectory("sim-sockets");
        Path created = directory;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> delete(created.toFile())));
      }
    } catch (IOException e) {
      throw new IllegalStateException("no directory for local sockets: " + e, e);
    }
    // Short whatever the name: a Unix socket's path has about 100 bytes.
    return directory.resolve(Long.toString(IDS.incrementAndGet()));
  }

  private static void delete(File directory) {
    File[] files = directory.listFiles();
    if (files != null) for (File file : files) file.delete();
    directory.delete();
  }

  /** The name of [address] as adb writes it: {@code localabstract:scrcpy}. */
  private static String name(LocalSocketAddress address) {
    String space =
        switch (address.getNamespace()) {
          case ABSTRACT -> "localabstract";
          case RESERVED -> "localreserved";
          case FILESYSTEM -> "localfilesystem";
        };
    return space + ":" + address.getName();
  }

  /** A server listening on [address]. */
  public static Server listen(LocalSocketAddress address) throws IOException {
    String name = name(address);
    Path path = newPath();
    if (BOUND.putIfAbsent(name, path) != null) throw new IOException("Address already in use");
    try {
      ServerSocketChannel channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      channel.bind(UnixDomainSocketAddress.of(path));
      return DeviceProcesses.own(new Server(name, path, channel));
    } catch (IOException | RuntimeException e) {
      BOUND.remove(name, path);
      throw e;
    }
  }

  /** A connection to the server listening on [address]. */
  public static SocketChannel connect(LocalSocketAddress address) throws IOException {
    Path path = BOUND.get(name(address));
    if (path == null) throw new IOException("Connection refused");
    return DeviceProcesses.own(SocketChannel.open(UnixDomainSocketAddress.of(path)));
  }

  /** A descriptor that {@link #channel} knows [channel] by. */
  public static FileDescriptor descriptor(SocketChannel channel) {
    FileDescriptor descriptor = new FileDescriptor();
    DESCRIPTORS.put(descriptor, channel);
    return descriptor;
  }

  /** The local socket [descriptor] is of, or null for any other file. */
  public static SocketChannel channel(FileDescriptor descriptor) {
    return DESCRIPTORS.get(descriptor);
  }

  /** A bound name, until it is closed. */
  public static final class Server implements Closeable {
    private final String name;
    private final Path path;
    private final ServerSocketChannel channel;

    private Server(String name, Path path, ServerSocketChannel channel) {
      this.name = name;
      this.path = path;
      this.channel = channel;
    }

    public SocketChannel accept() throws IOException {
      return DeviceProcesses.own(channel.accept());
    }

    @Override
    public void close() throws IOException {
      BOUND.remove(name, path);
      channel.close();
      Files.deleteIfExists(path);
    }
  }
}
