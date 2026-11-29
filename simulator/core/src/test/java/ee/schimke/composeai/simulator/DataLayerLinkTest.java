package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** The link to the hub over a Unix socket, as a sandboxed simulator reaches it. */
public class DataLayerLinkTest {

  @Test
  public void anAbsolutePathIsASocketAndAnythingElseAPort() {
    assertTrue(DataLayerLink.isSocketPath("/state/s-1/dl.sock"));
    assertFalse(DataLayerLink.isSocketPath("41234"));
  }

  @Test
  public void framesCrossAUnixSocketBothWaysWhileTheReaderWaits() throws Exception {
    File dir = Files.createTempDirectory("link").toFile();
    File path = new File(dir, "dl.sock");
    try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      server.bind(UnixDomainSocketAddress.of(path.toPath()));
      LinkedBlockingQueue<String> heard = new LinkedBlockingQueue<>();
      CountDownLatch closed = new CountDownLatch(1);
      DataLayerLink link = DataLayerLink.connect(path.getPath(), heard::add, closed::countDown);
      try (SocketChannel hub = server.accept()) {
        DataInputStream in = new DataInputStream(Channels.newInputStream(hub));
        // The link's reader is already blocked waiting for a frame: a send must still go out.
        link.send("{\"type\":\"hello\"}");
        byte[] frame = new byte[in.readInt()];
        in.readFully(frame);
        assertEquals("{\"type\":\"hello\"}", new String(frame, StandardCharsets.UTF_8));
        DataOutputStream out = new DataOutputStream(Channels.newOutputStream(hub));
        byte[] reply = "{\"type\":\"bye\"}".getBytes(StandardCharsets.UTF_8);
        out.writeInt(reply.length);
        out.write(reply);
        out.flush();
        assertEquals("{\"type\":\"bye\"}", heard.poll(10, TimeUnit.SECONDS));
      }
      assertTrue("the hub closing ends the link", closed.await(10, TimeUnit.SECONDS));
      link.close();
    } finally {
      path.delete();
      dir.delete();
    }
  }
}
