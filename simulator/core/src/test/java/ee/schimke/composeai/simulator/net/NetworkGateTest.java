package ee.schimke.composeai.simulator.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

public class NetworkGateTest {

  @BeforeClass
  public static void install() {
    List<String> seams = NetworkGate.install();
    assertTrue(seams.toString(), seams.contains("sockets"));
  }

  @After
  public void online() {
    NetworkGate.configure(true, 0, 0, Collections.emptyList());
    NetworkGate.configureLan(true, Collections.emptyMap());
  }

  @Test
  public void homeNetworkNamesAreUnreachableOffTheHomeNetwork() throws IOException {
    NetworkGate.configureLan(
        true, Map.of("homeassistant.local", "10.0.2.2", "*.home.example", "192.168.1.40"));
    assertTrue(NetworkGate.isLanName("homeassistant.local"));
    assertTrue(NetworkGate.isLanName("nas.home.example"));
    assertTrue(NetworkGate.isLanName("printer.lan"));
    assertTrue(NetworkGate.isLanName("router.home.arpa"));
    assertTrue(!NetworkGate.isLanName("example.com"));
    assertTrue(!NetworkGate.isLanName("192.168.1.40"));
    assertTrue(!NetworkGate.unreachable("homeassistant.local"));
    assertEquals("10.0.2.2", NetworkGate.lanAddress("homeassistant.local").getHostAddress());
    assertEquals("homeassistant.local", NetworkGate.lanAddress("homeassistant.local").getHostName());
    assertEquals("192.168.1.40", NetworkGate.lanAddress("nas.home.example").getHostAddress());
    assertNull(NetworkGate.lanAddress("printer.lan"));

    // A watch on Bluetooth, or a phone on cellular: the names are gone, the addresses are not.
    NetworkGate.configureLan(false, Map.of("homeassistant.local", "10.0.2.2"));
    assertTrue(NetworkGate.unreachable("homeassistant.local"));
    assertTrue(NetworkGate.unreachable("printer.lan"));
    assertTrue(!NetworkGate.unreachable("example.com"));
    assertNull(NetworkGate.lanAddress("homeassistant.local"));
    InetSocketAddress ha =
        new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 2, 2}), 8123);
    IOException byName = NetworkGate.refusal("homeassistant.local", ha);
    assertTrue(byName instanceof UnknownHostException);
    assertEquals(
        "Unable to resolve host \"homeassistant.local\": No address associated with hostname",
        byName.getMessage());
    assertNull(NetworkGate.refusal("10.0.2.2", ha));
  }

  @Test
  public void theResolverAnswersHomeNamesOnlyOnTheHomeNetwork() throws Exception {
    // The resolver seam needs Java 18+.
    Assume.assumeTrue(NetworkGate.install().contains("resolver"));
    NetworkGate.configureLan(true, Map.of("homeassistant.local", "10.0.2.2"));
    InetAddress ha = InetAddress.getByName("homeassistant.local");
    assertEquals("10.0.2.2", ha.getHostAddress());
    assertEquals("homeassistant.local", ha.getHostName());
    NetworkGate.configureLan(false, Map.of("homeassistant.local", "10.0.2.2"));
    try {
      InetAddress.getByName("homeassistant.local");
      fail("resolved off the home network");
    } catch (UnknownHostException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("No address associated with hostname"));
    }
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread echo = echo(server);
      NetworkGate.configureLan(true, Map.of("echo.local", "127.0.0.1"));
      try (Socket socket = new Socket("echo.local", server.getLocalPort())) {
        socket.getOutputStream().write(7);
        assertEquals(7, socket.getInputStream().read());
      }
      echo.join(5_000);
    }
  }

  @Test
  public void offlineRefusesNamesAndAddressesButNotTheMachineItself() throws IOException {
    NetworkGate.configure(false, 0, 0, Collections.emptyList());
    IOException byName =
        NetworkGate.refusal(
            "example.com",
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {93, 1, 2, 3}), 443));
    assertTrue(byName instanceof UnknownHostException);
    assertEquals(
        "Unable to resolve host \"example.com\": No address associated with hostname",
        byName.getMessage());
    IOException byAddress =
        NetworkGate.refusal(
            "93.1.2.3",
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {93, 1, 2, 3}), 443));
    assertTrue(byAddress instanceof ConnectException);
    assertTrue(byAddress.getMessage(), byAddress.getMessage().contains("ENETUNREACH"));
    assertNull(
        NetworkGate.refusal(
            "127.0.0.1", new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080)));
    assertTrue(NetworkGate.unreachable("example.com"));
    assertTrue(!NetworkGate.unreachable("localhost"));
  }

  @Test
  public void blockedHostsAndWildcards() {
    NetworkGate.configure(true, 0, 0, List.of("ads.example.com", "*.tracker.net"));
    assertTrue(NetworkGate.isBlocked("ADS.example.com"));
    assertTrue(NetworkGate.isBlocked("a.b.tracker.net"));
    assertTrue(NetworkGate.isBlocked("tracker.net"));
    assertTrue(!NetworkGate.isBlocked("example.com"));
    assertTrue(!NetworkGate.unreachable("example.com"));
  }

  @Test
  public void aStandInsHostsStayRefusedWhateverThePersonBlocks() {
    NetworkGate.refuseHosts(List.of("*.Backend.invalid"));
    NetworkGate.refuseHosts(List.of("other.invalid"));
    NetworkGate.configure(true, 0, 0, Collections.emptyList());
    assertTrue(NetworkGate.unreachable("api.backend.invalid"));
    assertTrue(NetworkGate.unreachable("other.invalid"));
    assertTrue(!NetworkGate.unreachable("example.com"));
    assertEquals(Collections.emptyList(), NetworkGate.state().get("blocked"));
  }

  @Test
  public void aStandInCanRefuseOnePathOfASharedHost() throws Exception {
    NetworkGate.refuseHosts(List.of("shared.invalid/auth/"));
    assertTrue(NetworkGate.isRefusedPath(URI.create("https://Shared.invalid/auth/v1?key=k")));
    assertTrue(!NetworkGate.isRefusedPath(URI.create("https://shared.invalid/drive/v3")));
    assertTrue(!NetworkGate.isRefusedPath(URI.create("socket://shared.invalid:443")));
    assertTrue(!NetworkGate.unreachable("shared.invalid"));
    try {
      URI.create("https://shared.invalid/auth/v1").toURL().openConnection().getInputStream();
      fail("reached a refused path");
    } catch (UnknownHostException expected) {
      assertTrue(expected.getMessage().contains("No address associated with hostname"));
    }
  }

  @Test
  public void aBlockedAddressRefusesTheSocketAndCutsOneOpen() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread echo = echo(server);
      Socket socket = new Socket();
      socket.connect(
          new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()));
      socket.getOutputStream().write(1);
      assertEquals(1, socket.getInputStream().read());

      NetworkGate.configure(true, 0, 0, List.of("127.0.0.1"));
      try {
        socket.getOutputStream().write(2);
        socket.getInputStream().read();
        fail("an open connection to a blocked host is cut");
      } catch (IOException expected) {
        // Cut.
      }
      try (Socket again = new Socket()) {
        again.connect(
            new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()));
        fail("connected to a blocked address");
      } catch (ConnectException expected) {
        assertTrue(expected.getMessage().contains("ENETUNREACH"));
      }
      socket.close();
      echo.interrupt();
    }
  }

  @Test
  public void aBandwidthCapSlowsTheStreams() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread echo = echo(server);
      // 80 kbps: 10 kB a second, so 4 kB each way takes about 0.8 s.
      NetworkGate.configure(true, 100, 80, Collections.emptyList());
      long start = System.nanoTime();
      try (Socket socket = new Socket()) {
        socket.connect(
            new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()));
        OutputStream out = socket.getOutputStream();
        InputStream in = socket.getInputStream();
        out.write(new byte[4000]);
        int total = 0;
        byte[] buffer = new byte[1024];
        while (total < 4000) total += in.read(buffer);
      }
      long ms = (System.nanoTime() - start) / 1_000_000;
      assertTrue("took " + ms + " ms", ms >= 700);
      echo.interrupt();
    }
  }

  @Test
  public void anSslServerSocketAcceptsOnceTheGateIsInstalled() throws Exception {
    // A platform server socket refuses to accept into the gate's client sockets, which is what an
    // SSLServerSocket accepts into: an app's TLS server took no connections at all.
    java.security.KeyStore keys = java.security.KeyStore.getInstance("PKCS12");
    try (InputStream in =
        NetworkGateTest.class.getResourceAsStream("/network-security/server.p12")) {
      keys.load(in, "changeit".toCharArray());
    }
    javax.net.ssl.KeyManagerFactory kmf =
        javax.net.ssl.KeyManagerFactory.getInstance("SunX509", "SunJSSE");
    kmf.init(keys, "changeit".toCharArray());
    javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS", "SunJSSE");
    context.init(kmf.getKeyManagers(), null, null);
    try (ServerSocket server =
        context.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      server.setSoTimeout(10_000);
      Thread client =
          new Thread(
              () -> {
                try (Socket socket =
                    new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                  socket.getOutputStream().write('x');
                  socket.getInputStream().read();
                } catch (IOException e) {
                  // The server's side is what this test reads.
                }
              });
      client.setDaemon(true);
      client.start();
      try (Socket accepted = server.accept()) {
        assertTrue(accepted instanceof javax.net.ssl.SSLSocket);
      }
      client.join(10_000);
    }
  }

  @Test
  public void anAcceptedConnectionIsNotShaped() throws Exception {
    // The gate shapes the client end of a connection; the end a server here accepts passes through,
    // as before server sockets were the gate's.
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        java.nio.channels.SocketChannel client =
            java.nio.channels.SocketChannel.open(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()))) {
      server.setSoTimeout(10_000);
      try (Socket accepted = server.accept()) {
        NetworkGate.configure(true, 1_000, 0, Collections.emptyList());
        client.write(java.nio.ByteBuffer.wrap(new byte[] {'b'}));
        long start = System.nanoTime();
        accepted.getOutputStream().write('a');
        assertEquals('b', accepted.getInputStream().read());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue("took " + ms + " ms", ms < 500);
      }
    }
  }

  @Test
  public void emulatorHostAliasRoutesToLoopback() throws Exception {
    assertTrue(NetworkGate.isEmulatorHostAlias("10.0.2.2"));
    InetSocketAddress rewritten =
        NetworkGate.rewriteAddress(new InetSocketAddress("10.0.2.2", 8080));
    assertTrue(rewritten.getAddress().isLoopbackAddress());
    assertEquals(8080, rewritten.getPort());

    NetworkGate.configure(false, 0, 0, Collections.emptyList());
    assertTrue(!NetworkGate.unreachable("10.0.2.2"));
    assertNull(NetworkGate.refusal("10.0.2.2", new InetSocketAddress("10.0.2.2", 8080)));

    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread echo = echo(server);
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("10.0.2.2", server.getLocalPort()), 2000);
        socket.getOutputStream().write(42);
        assertEquals(42, socket.getInputStream().read());
      }
      echo.interrupt();
    }
  }

  private static Thread echo(ServerSocket server) {
    Thread thread =
        new Thread(
            () -> {
              try (Socket client = server.accept()) {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                byte[] buffer = new byte[1024];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
              } catch (IOException e) {
                // Done.
              }
            });
    thread.setDaemon(true);
    thread.start();
    return thread;
  }
}
