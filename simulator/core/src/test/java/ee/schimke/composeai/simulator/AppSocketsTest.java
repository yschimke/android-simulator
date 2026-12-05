package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.nio.channels.UnsupportedAddressTypeException;
import org.junit.Test;
import org.objectweb.asm.Opcodes;

/** {@link AppSockets}: a datagram the host cannot route fails as Android's {@code sendto} does. */
public class AppSocketsTest {

  /** A socket on a host without IPv6, sending to an IPv6 address. */
  private static final class Ipv4Only extends DatagramSocket {
    Ipv4Only() throws SocketException {
      super((java.net.SocketAddress) null);
    }

    @Override
    public void send(DatagramPacket p) {
      throw new UnsupportedAddressTypeException();
    }
  }

  @Test
  public void anUnroutableAddressFamilyIsAnIOException() throws Exception {
    try (DatagramSocket socket = new Ipv4Only()) {
      DatagramPacket packet = new DatagramPacket(new byte[1], 1);
      IOException e =
          assertThrows(SocketException.class, () -> AppSockets.send(socket, packet));
      assertTrue(e.getMessage().contains("ENETUNREACH"));
      assertEquals(UnsupportedAddressTypeException.class, e.getCause().getClass());
    }
  }

  @Test
  public void theConverterRewritesDatagramSends() {
    assertTrue(
        ApkClassConverter.isDatagramSend(
            Opcodes.INVOKEVIRTUAL, "java/net/DatagramSocket", "send", "(Ljava/net/DatagramPacket;)V"));
    assertTrue(
        ApkClassConverter.isDatagramSend(
            Opcodes.INVOKEVIRTUAL,
            "java/net/MulticastSocket",
            "send",
            "(Ljava/net/DatagramPacket;)V"));
    assertFalse(
        ApkClassConverter.isDatagramSend(
            Opcodes.INVOKEVIRTUAL,
            "java/net/DatagramSocket",
            "receive",
            "(Ljava/net/DatagramPacket;)V"));
  }
}
