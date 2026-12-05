package ee.schimke.composeai.simulator;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.nio.channels.UnsupportedAddressTypeException;

/**
 * {@code DatagramSocket.send} as the app's own code calls it: a packet to an address of a family
 * the host has no route for fails as on Android, with a {@link SocketException} ({@code ENETUNREACH}).
 *
 * <p>On a host without IPv6 the JDK opens IPv4-only sockets, and sending one an IPv6 address throws
 * {@link UnsupportedAddressTypeException}, a runtime exception, where Android's {@code sendto}
 * throws an {@link IOException}. Resolvers that try each of a name server's addresses in turn catch
 * the latter: K-9 Mail's minidns, resolving iteratively from the root servers (IPv6 among them),
 * crashed its account setup.
 *
 * <p>{@link ApkClassConverter} rewrites the APK's calls to {@code DatagramSocket.send} here.
 */
public final class AppSockets {

  private AppSockets() {}

  public static void send(DatagramSocket socket, DatagramPacket packet) throws IOException {
    try {
      socket.send(packet);
    } catch (UnsupportedAddressTypeException e) {
      SocketException unreachable =
          new SocketException("sendto failed: ENETUNREACH (Network is unreachable)");
      unreachable.initCause(e);
      throw unreachable;
    }
  }
}
