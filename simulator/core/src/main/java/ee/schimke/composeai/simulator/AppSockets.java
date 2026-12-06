package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.pm.PackageManager;
import android.os.Build;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.channels.UnsupportedAddressTypeException;
import org.robolectric.RuntimeEnvironment;

/**
 * {@code DatagramSocket.send} as the app's own code calls it: a packet to an address of a family
 * the host has no route for fails as on Android, with a {@link SocketException} ({@code ENETUNREACH}).
 *
 * <p>On Android 17 (API 37+), apps targeting API 37+ must hold {@code
 * android.permission.ACCESS_LOCAL_NETWORK} before sending traffic to local network addresses
 * (RFC 1918, link-local, CGNAT, ULA, multicast, or broadcast; excluding loopback and DNS port 53).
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

  static final String ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";

  private AppSockets() {}

  public static void send(DatagramSocket socket, DatagramPacket packet) throws IOException {
    checkLocalNetworkPermission(packet);
    try {
      socket.send(packet);
    } catch (UnsupportedAddressTypeException e) {
      SocketException unreachable =
          new SocketException("sendto failed: ENETUNREACH (Network is unreachable)");
      unreachable.initCause(e);
      throw unreachable;
    }
  }

  static void checkLocalNetworkPermission(DatagramPacket packet) throws SocketException {
    if (packet == null) return;
    int sdk;
    Application app;
    try {
      sdk = Build.VERSION.SDK_INT;
      if (sdk < 37) return;
      app = RuntimeEnvironment.getApplication();
      if (app == null || Permissions.targetSdk(app) < 37) return;
    } catch (LinkageError ignored) {
      return;
    }
    if (!isLocalNetworkTarget(packet.getAddress(), packet.getPort())) return;
    if (app.checkSelfPermission(ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
      throw new SocketException("sendto failed: EPERM (Operation not permitted)");
    }
  }

  /**
   * Whether sending to [address]:[port] targets the local network and therefore requires {@code
   * ACCESS_LOCAL_NETWORK} on Android 17 (API 37+). Loopback and DNS (port 53) are exempt.
   */
  static boolean isLocalNetworkTarget(InetAddress address, int port) {
    if (address == null || address.isLoopbackAddress() || port == 53) return false;
    if (address.isSiteLocalAddress()
        || address.isLinkLocalAddress()
        || address.isMulticastAddress()) {
      return true;
    }
    byte[] raw = address.getAddress();
    if (address instanceof Inet4Address && raw.length == 4) {
      int b0 = raw[0] & 0xff;
      int b1 = raw[1] & 0xff;
      // 255.255.255.255 broadcast
      if (b0 == 255 && b1 == 255 && (raw[2] & 0xff) == 255 && (raw[3] & 0xff) == 255) return true;
      // 100.64.0.0/10 CGNAT / shared address space
      if (b0 == 100 && (b1 & 0xc0) == 64) return true;
    } else if (address instanceof Inet6Address && raw.length == 16) {
      // fc00::/7 Unique Local Address (ULA)
      if ((raw[0] & 0xfe) == 0xfc) return true;
    }
    return false;
  }
}
