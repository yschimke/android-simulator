package ee.schimke.composeai.simulator.net;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A Wireshark capture (pcapng) of the app's TCP connections, taken at {@link NetworkGate}'s socket
 * seam: the bytes each socket sent and received, in the order the app wrote and read them, framed
 * as TCP segments over IP with a handshake at the start and a FIN (or RST, when the network cut it)
 * at the end. Wireshark then dissects them as it would a device's traffic: HTTP/1.1 and WebSocket
 * in the clear, HTTP/2 over cleartext, and for HTTPS the TLS handshake (SNI, ALPN, certificates)
 * with the application data encrypted.
 *
 * <p>The packets are reconstructed, not sniffed: there is no kernel capture, so the TCP layer
 * (sequence numbers, ACKs, windows, segment sizes) is synthetic, and a read's timestamp is when the
 * app read the bytes, not when they arrived. The payload bytes are exact. Names the app looked up
 * go in name-resolution records, so Wireshark shows them in place of the addresses. A socket whose
 * bind address is the wildcard is shown as the emulator's device address ({@code 10.0.2.15}, {@code
 * fec0::15}).
 *
 * <p>Writing happens on a thread of its own, through a bounded queue: a socket never waits on the
 * disk (or on a Wireshark reading a named pipe), and what a full queue could not take is counted as
 * {@code dropped}. Outside the sandbox, like the rest of this package.
 */
public final class PcapCapture {

  /** A path makes the simulator capture from launch ({@code --pcap}). */
  public static final String PATH_PROPERTY = "composeai.simulator.pcap";

  /** The largest TCP payload per segment: well under IPv4's 64 KiB packet limit. */
  static final int MAX_SEGMENT = 16 * 1024;

  static final int QUEUE_BLOCKS = 8192;
  static final InetAddress DEVICE_V4 = address("10.0.2.15");
  static final InetAddress DEVICE_V6 = address("fec0::15");

  private static volatile Capture current;
  private static boolean shutdownHook;

  private PcapCapture() {}

  /** Starts capturing to [file], ending a capture already running. Returns the state. */
  public static synchronized Map<String, Object> start(File file) {
    if (current != null) current.stop();
    if (!shutdownHook) {
      // The simulator ends with System.exit (quit, the control channel's end): a capture still
      // running is finished first, its queue written out, within the writer's own bounds.
      Runtime.getRuntime().addShutdownHook(new Thread(PcapCapture::stop, "pcap-finish"));
      shutdownHook = true;
    }
    File parent = file.getAbsoluteFile().getParentFile();
    if (parent != null) parent.mkdirs();
    current = new Capture(file);
    return state();
  }

  /** Ends the capture, its file complete. Returns what it wrote; nothing running is no error. */
  public static synchronized Map<String, Object> stop() {
    Capture capture = current;
    current = null;
    if (capture == null) return state();
    capture.stop();
    return capture.describe(false);
  }

  /** Whether a capture runs, where to, and what it has written. */
  public static Map<String, Object> state() {
    Capture capture = current;
    if (capture == null) {
      Map<String, Object> off = new LinkedHashMap<>();
      off.put("capturing", false);
      return off;
    }
    return capture.describe(true);
  }

  /** Starts a capture from launch when {@link #PATH_PROPERTY} is set. */
  public static void startFromProperty() {
    String path = System.getProperty(PATH_PROPERTY);
    if (path != null && !path.isBlank()) start(new File(path));
  }

  /**
   * The flow of [socket] in the running capture, begun now (handshake included) if it has none in
   * this capture; null when nothing captures.
   */
  static Flow flow(
      Flow existing,
      java.util.function.Supplier<InetSocketAddress> local,
      InetSocketAddress remote,
      String host) {
    Capture capture = current;
    if (capture == null) return null;
    if (existing != null && existing.capture == capture) return existing;
    if (remote == null || remote.getAddress() == null) return null;
    return capture.open(local.get(), remote, host);
  }

  private static InetAddress address(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }

  /** One capture file and the thread writing it. */
  static final class Capture {
    private static final byte[] END = new byte[0];

    final File file;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_BLOCKS);
    private final Thread writer;
    private final long baseMicros = HostClock.millis() * 1000;
    private final long baseNanos = HostClock.nanos();
    private final Set<String> named = ConcurrentHashMap.newKeySet();
    private final AtomicLong packets = new AtomicLong();
    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong connections = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private volatile String error;

    Capture(File file) {
      this.file = file;
      offer(Pcapng.sectionHeader("android-simulator"));
      offer(Pcapng.interfaceDescription("simulator", "the app's TCP connections, reconstructed"));
      writer = new Thread(this::write, "pcap-writer");
      writer.setDaemon(true);
      writer.start();
    }

    Flow open(InetSocketAddress local, InetSocketAddress remote, String host) {
      connections.incrementAndGet();
      InetAddress remoteAddress = remote.getAddress();
      if (host != null && !host.equals(remoteAddress.getHostAddress())) {
        String key = remoteAddress.getHostAddress() + " " + host;
        if (named.add(key)) offer(Pcapng.nameResolution(remoteAddress, host));
      }
      return new Flow(this, localFor(local, remoteAddress), remoteAddress, remote.getPort());
    }

    private static InetSocketAddress localFor(InetSocketAddress local, InetAddress remote) {
      boolean v6 = remote instanceof Inet6Address;
      InetAddress address = local == null ? null : local.getAddress();
      boolean usable =
          address != null
              && !address.isAnyLocalAddress()
              && (v6 ? address instanceof Inet6Address : address instanceof Inet4Address);
      if (!usable) address = v6 ? DEVICE_V6 : DEVICE_V4;
      int port = local == null || local.getPort() <= 0 ? ephemeralPort() : local.getPort();
      return new InetSocketAddress(address, port);
    }

    private static int ephemeralPort() {
      return ThreadLocalRandom.current().nextInt(40000, 60000);
    }

    long micros() {
      return baseMicros + (HostClock.nanos() - baseNanos) / 1000;
    }

    void packet(byte[] ip, int payload) {
      if (offer(Pcapng.enhancedPacket(micros(), ip))) {
        packets.incrementAndGet();
        bytes.addAndGet(payload);
      }
    }

    private boolean offer(byte[] block) {
      if (queue.offer(block)) return true;
      dropped.incrementAndGet();
      return false;
    }

    private void write() {
      try (OutputStream out = new BufferedOutputStream(new FileOutputStream(file), 1 << 16)) {
        while (true) {
          byte[] block = queue.take();
          if (block == END) break;
          out.write(block);
          // Flushed whenever caught up, so a Wireshark reading a pipe sees each packet.
          if (queue.isEmpty()) out.flush();
        }
      } catch (IOException e) {
        error = String.valueOf(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    void stop() {
      try {
        if (!queue.offer(END, 2, TimeUnit.SECONDS)) error = "the writer did not catch up";
        writer.join(TimeUnit.SECONDS.toMillis(5));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    Map<String, Object> describe(boolean capturing) {
      Map<String, Object> state = new LinkedHashMap<>();
      state.put("capturing", capturing);
      state.put("path", file.getPath());
      state.put("connections", connections.get());
      state.put("packets", packets.get());
      state.put("bytes", bytes.get());
      state.put("dropped", dropped.get());
      if (error != null) state.put("error", error);
      return state;
    }
  }

  /**
   * One TCP connection's synthetic segments. The app's side is the client: what it writes goes from
   * [local] to [remote], what it reads the other way, and each burst is ACKed by its peer.
   */
  static final class Flow {
    final Capture capture;
    private final InetAddress localAddress;
    private final int localPort;
    private final InetAddress remoteAddress;
    private final int remotePort;
    private long localSeq;
    private long remoteSeq;
    private boolean closed;

    Flow(Capture capture, InetSocketAddress local, InetAddress remoteAddress, int remotePort) {
      this.capture = capture;
      this.localAddress = local.getAddress();
      this.localPort = local.getPort();
      this.remoteAddress = remoteAddress;
      this.remotePort = remotePort;
      ThreadLocalRandom random = ThreadLocalRandom.current();
      localSeq = random.nextInt() & 0xffffffffL;
      remoteSeq = random.nextInt() & 0xffffffffL;
      synchronized (this) {
        out(Pcapng.TCP_SYN, 0, null, 0, 0);
        localSeq++;
        in(Pcapng.TCP_SYN | Pcapng.TCP_ACK, null, 0, 0);
        remoteSeq++;
        out(Pcapng.TCP_ACK, remoteSeq, null, 0, 0);
      }
    }

    /** The app wrote [length] bytes of [data] from [offset]. */
    synchronized void sent(byte[] data, int offset, int length) {
      if (closed || length <= 0) return;
      for (int done = 0; done < length; ) {
        int n = Math.min(MAX_SEGMENT, length - done);
        out(Pcapng.TCP_PSH | Pcapng.TCP_ACK, remoteSeq, data, offset + done, n);
        localSeq += n;
        done += n;
      }
      in(Pcapng.TCP_ACK, null, 0, 0);
    }

    /** The app read [length] bytes into [data] at [offset]. */
    synchronized void received(byte[] data, int offset, int length) {
      if (closed || length <= 0) return;
      for (int done = 0; done < length; ) {
        int n = Math.min(MAX_SEGMENT, length - done);
        in(Pcapng.TCP_PSH | Pcapng.TCP_ACK, data, offset + done, n);
        remoteSeq += n;
        done += n;
      }
      out(Pcapng.TCP_ACK, remoteSeq, null, 0, 0);
    }

    /** The app closed the socket ([reset] false), or the network cut it. */
    synchronized void closed(boolean reset) {
      if (closed) return;
      closed = true;
      if (reset) {
        in(Pcapng.TCP_RST | Pcapng.TCP_ACK, null, 0, 0);
        return;
      }
      out(Pcapng.TCP_FIN | Pcapng.TCP_ACK, remoteSeq, null, 0, 0);
      localSeq++;
      in(Pcapng.TCP_FIN | Pcapng.TCP_ACK, null, 0, 0);
      remoteSeq++;
      out(Pcapng.TCP_ACK, remoteSeq, null, 0, 0);
    }

    private void out(int flags, long ack, byte[] data, int offset, int length) {
      capture.packet(
          Pcapng.tcp(
              localAddress,
              localPort,
              remoteAddress,
              remotePort,
              localSeq,
              (flags & Pcapng.TCP_ACK) != 0 ? ack : 0,
              flags,
              data,
              offset,
              length),
          length);
    }

    private void in(int flags, byte[] data, int offset, int length) {
      capture.packet(
          Pcapng.tcp(
              remoteAddress,
              remotePort,
              localAddress,
              localPort,
              remoteSeq,
              (flags & Pcapng.TCP_ACK) != 0 ? localSeq : 0,
              flags,
              data,
              offset,
              length),
          length);
    }
  }
}
