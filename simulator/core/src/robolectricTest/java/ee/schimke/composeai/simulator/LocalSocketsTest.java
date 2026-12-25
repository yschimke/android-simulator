package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowLinux;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowLocalSocketImpl;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/** {@link LocalSockets}: {@code LocalSocket} and {@code LocalServerSocket} on the host's. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = {SimulatorShadowLocalSocketImpl.class, SimulatorShadowLinux.class})
public class LocalSocketsTest {

  private static JSONObject command(String op, String name) throws Exception {
    return LocalSockets.command(new JSONObject().put("op", op).put("name", name));
  }

  /** Answers one connection with what it read, reversed. */
  private static CompletableFuture<Void> answerOne(LocalServerSocket server) {
    return CompletableFuture.runAsync(
        () -> {
          try (LocalSocket client = server.accept()) {
            byte[] read = client.getInputStream().readNBytes(3);
            byte[] back = {read[2], read[1], read[0]};
            client.getOutputStream().write(back);
          } catch (IOException e) {
            throw new IllegalStateException(e);
          }
        });
  }

  @Test
  public void aClientOfTheDevicesReachesItsServer() throws Exception {
    try (LocalServerSocket server = new LocalServerSocket("echo");
        LocalSocket client = new LocalSocket()) {
      CompletableFuture<Void> answered = answerOne(server);
      client.connect(new LocalSocketAddress("echo"));
      client.getOutputStream().write("abc".getBytes(StandardCharsets.US_ASCII));
      assertEquals("cba", new String(client.getInputStream().readAllBytes()));
      answered.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  public void theHostReachesItByThePathFound() throws Exception {
    LocalServerSocket server = new LocalServerSocket("echo");
    CompletableFuture<Void> answered = answerOne(server);
    String path = command("find", "localabstract:echo").getString("path");
    try (SocketChannel client = SocketChannel.open(UnixDomainSocketAddress.of(path))) {
      Channels.newOutputStream(client).write("abc".getBytes(StandardCharsets.US_ASCII));
      assertEquals("cba", new String(Channels.newInputStream(client).readAllBytes()));
    }
    answered.get(10, TimeUnit.SECONDS);
    server.close();
    assertTrue(command("find", "localabstract:echo").isNull("path"));
    assertTrue(!new File(path).exists());
  }

  @Test
  public void aNameIsTakenOnceAndOnlyWhileOpen() throws Exception {
    LocalServerSocket first = new LocalServerSocket("name");
    assertThrows(IOException.class, () -> new LocalServerSocket("name"));
    first.close();
    new LocalServerSocket("name").close();
    IOException refused =
        assertThrows(
            IOException.class, () -> new LocalSocket().connect(new LocalSocketAddress("name")));
    assertEquals("Connection refused", refused.getMessage());
  }

  @Test
  public void itsDescriptorIsWrittenToWithOs() throws Exception {
    try (LocalServerSocket server = new LocalServerSocket("echo")) {
      LocalSocket client = new LocalSocket();
      CompletableFuture<Void> answered = answerOne(server);
      client.connect(new LocalSocketAddress("echo"));
      ByteBuffer bytes = ByteBuffer.wrap("abc".getBytes(StandardCharsets.US_ASCII));
      assertEquals(3, Os.write(client.getFileDescriptor(), bytes));
      assertEquals(0, bytes.remaining());
      assertEquals("cba", new String(client.getInputStream().readAllBytes()));
      answered.get(10, TimeUnit.SECONDS);
      FileDescriptor descriptor = client.getFileDescriptor();
      client.close();
      ErrnoException broken =
          assertThrows(ErrnoException.class, () -> Os.write(descriptor, ByteBuffer.allocate(1)));
      assertEquals(OsConstants.EPIPE, broken.errno);
    }
  }

  @Test
  public void aClientReachesAHostListeningWhereItReserved() throws Exception {
    String path = command("reserve", "localabstract:back").getString("path");
    try (ServerSocketChannel host = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        LocalSocket client = new LocalSocket()) {
      host.bind(UnixDomainSocketAddress.of(Path.of(path)));
      client.connect(new LocalSocketAddress("back"));
      try (SocketChannel accepted = host.accept()) {
        client.getOutputStream().write(7);
        assertEquals(7, Channels.newInputStream(accepted).read());
      }
    }
    assertNotEquals("", path);
    assertTrue(command("release", "localabstract:back").getBoolean("released"));
  }
}
