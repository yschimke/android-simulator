package ee.schimke.composeai.simulator.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PcapCaptureTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  private static HttpServer server;
  private static int port;

  @BeforeClass
  public static void start() throws IOException {
    assertTrue(NetworkGate.install().contains("sockets"));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hello",
        ex -> {
          byte[] body = "hello pcap".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "text/plain");
          ex.sendResponseHeaders(200, body.length);
          try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    port = server.getAddress().getPort();
  }

  @AfterClass
  public static void stop() {
    server.stop(0);
    PcapCapture.stop();
  }

  @Test
  public void capturesAConnectionAsTcpSegmentsWithItsExactBytes() throws IOException {
    File file = temp.newFile("app.pcapng");
    PcapCapture.start(file);
    assertEquals("hello pcap", get("http://localhost:" + port + "/hello"));
    Map<String, Object> state = PcapCapture.stop();
    assertEquals(false, state.get("capturing"));
    assertEquals(0L, state.get("dropped"));
    assertTrue(state.toString(), (Long) state.get("connections") >= 1);

    List<Block> blocks = read(file);
    assertEquals(Pcapng.SECTION_HEADER, blocks.get(0).type);
    assertEquals(Pcapng.INTERFACE_DESCRIPTION, blocks.get(1).type);
    assertTrue(blocks.stream().anyMatch(b -> b.type == Pcapng.NAME_RESOLUTION));

    ByteArrayOutputStream toServer = new ByteArrayOutputStream();
    ByteArrayOutputStream toApp = new ByteArrayOutputStream();
    int syns = 0;
    int fins = 0;
    for (Block b : blocks) {
      if (b.type != Pcapng.ENHANCED_PACKET) continue;
      ByteBuffer epb = ByteBuffer.wrap(b.body).order(ByteOrder.LITTLE_ENDIAN);
      int captured = epb.getInt(12);
      byte[] ip = new byte[captured];
      System.arraycopy(b.body, 20, ip, 0, captured);
      assertEquals(4, ip[0] >> 4);
      assertEquals(0, Pcapng.checksum(new byte[0], java.util.Arrays.copyOf(ip, 20)));
      int ihl = (ip[0] & 0x0f) * 4;
      int dstPort = ((ip[ihl + 2] & 0xff) << 8) | (ip[ihl + 3] & 0xff);
      int flags = ip[ihl + 13];
      if ((flags & Pcapng.TCP_SYN) != 0) syns++;
      if ((flags & Pcapng.TCP_FIN) != 0) fins++;
      int dataOffset = ((ip[ihl + 12] & 0xff) >> 4) * 4;
      int payload = ip.length - ihl - dataOffset;
      (dstPort == port ? toServer : toApp).write(ip, ihl + dataOffset, payload);
    }
    String request = toServer.toString(StandardCharsets.US_ASCII);
    String response = toApp.toString(StandardCharsets.US_ASCII);
    assertTrue(request, request.startsWith("GET /hello HTTP/1.1\r\n"));
    assertTrue(response, response.startsWith("HTTP/1.1 200 OK\r\n"));
    assertTrue(response, response.endsWith("hello pcap"));
    // A SYN and a SYN-ACK per connection, as many as the state counted (the JDK's client may
    // retry on a second), and a FIN each way for each one closed.
    assertEquals(2 * (Long) state.get("connections"), syns);
    assertEquals(0, fins % 2);
  }

  @Test
  public void capturesNothingWhenOff() throws IOException {
    PcapCapture.stop();
    assertFalse((Boolean) PcapCapture.state().get("capturing"));
    assertEquals("hello pcap", get("http://127.0.0.1:" + port + "/hello"));
  }

  /**
   * The simulator ends with System.exit: a capture still running is written out first. A named pipe
   * read slowly keeps the writer's queue full when the exit comes, as a live Wireshark can.
   */
  @Test
  public void exitFinishesACaptureStillRunning() throws Exception {
    File fifo = new File(temp.getRoot(), "exit.pcapng");
    Process mkfifo;
    try {
      mkfifo = new ProcessBuilder("mkfifo", fifo.getPath()).start();
    } catch (IOException e) {
      mkfifo = null;
    }
    assumeTrue("no mkfifo", mkfifo != null && mkfifo.waitFor() == 0);
    int bursts = 512; // 2 MiB
    Process jvm =
        new ProcessBuilder(
                new File(System.getProperty("java.home"), "bin/java").getPath(),
                "-cp",
                System.getProperty("java.class.path"),
                PcapExitMain.class.getName(),
                fifo.getPath(),
                String.valueOf(bursts))
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    ByteArrayOutputStream file = new ByteArrayOutputStream();
    try (InputStream in = new java.io.FileInputStream(fifo)) {
      byte[] chunk = new byte[16 * 1024];
      int n;
      while ((n = in.read(chunk)) > 0) {
        file.write(chunk, 0, n);
        Thread.sleep(2); // a slow reader
      }
    }
    assertTrue(jvm.waitFor(60, TimeUnit.SECONDS));
    assertEquals(0, jvm.exitValue());
    File copy = temp.newFile("exit-copy.pcapng");
    Files.write(copy.toPath(), file.toByteArray());
    long data = 0;
    for (Block b : read(copy)) {
      if (b.type != Pcapng.ENHANCED_PACKET) continue;
      int captured = ByteBuffer.wrap(b.body).order(ByteOrder.LITTLE_ENDIAN).getInt(12);
      data += captured - 40; // less the IPv4 and TCP headers
    }
    assertEquals(4096L * bursts, data);
  }

  /** A tshark that never answers is stopped at the timeout, not waited on forever. */
  @Test
  public void aStalledTsharkTimesOut() throws Exception {
    File script = temp.newFile("tshark");
    Files.writeString(script.toPath(), "#!/bin/sh\nsleep 60\n");
    assertTrue(script.setExecutable(true));
    File capture = temp.newFile("any.pcapng");
    String before = System.getProperty(Tshark.PROPERTY);
    long timeout = Tshark.timeoutSeconds;
    System.setProperty(Tshark.PROPERTY, script.getPath());
    Tshark.timeoutSeconds = 1;
    try {
      long started = System.nanoTime();
      assertEquals("tshark did not finish in 1 s", Tshark.summary(capture));
      assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10));
      assertTrue(Tshark.summary(temp.getRoot()).contains("is not a file"));
    } finally {
      Tshark.timeoutSeconds = timeout;
      if (before == null) System.clearProperty(Tshark.PROPERTY);
      else System.setProperty(Tshark.PROPERTY, before);
    }
  }

  /** Wireshark's own reading of the file, when tshark is installed; skipped when it is not. */
  @Test
  public void tsharkDissectsTheCaptureWithValidChecksums() throws Exception {
    assumeTrue("tshark is not installed", Tshark.find() != null);
    File file = temp.newFile("tshark.pcapng");
    PcapCapture.start(file);
    get("http://localhost:" + port + "/hello");
    PcapCapture.stop();

    String requests =
        tshark(
            file,
            "-Y",
            "http.request",
            "-T",
            "fields",
            "-e",
            "http.request.method",
            "-e",
            "http.request.uri");
    assertEquals("GET\t/hello", requests.strip());
    String responses =
        tshark(file, "-Y", "http.response", "-T", "fields", "-e", "http.response.code");
    assertEquals("200", responses.strip());
    String bad =
        tshark(
            file,
            "-o",
            "ip.check_checksum:TRUE",
            "-o",
            "tcp.check_checksum:TRUE",
            "-Y",
            "ip.checksum.status == 0 || tcp.checksum.status == 0 || _ws.malformed");
    assertEquals("", bad.strip());
    String summary = Tshark.summary(file);
    assertTrue(summary, summary.contains("TCP Conversations"));
  }

  /** HTTPS stays encrypted, but its handshake is Wireshark's to read: the SNI, here. */
  @Test
  public void tsharkReadsATlsClientHello() throws Exception {
    assumeTrue("tshark is not installed", Tshark.find() != null);
    File file = temp.newFile("tls.pcapng");
    try (java.net.ServerSocket listener =
        new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
      Thread accept =
          new Thread(
              () -> {
                try (java.net.Socket peer = listener.accept()) {
                  peer.getInputStream().read(new byte[4096]); // the ClientHello, then hang up
                } catch (IOException e) {
                  // The client gave up first.
                }
              });
      accept.start();
      PcapCapture.start(file);
      java.net.Socket plain = new java.net.Socket();
      plain.connect(new InetSocketAddress(listener.getInetAddress(), listener.getLocalPort()));
      try (javax.net.ssl.SSLSocket tls =
          (javax.net.ssl.SSLSocket)
              ((javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault())
                  .createSocket(plain, "example.com", listener.getLocalPort(), true)) {
        tls.startHandshake();
      } catch (IOException expected) {
        // The peer is no TLS server.
      }
      accept.join(5000);
      PcapCapture.stop();
    }
    String sni =
        tshark(
            file,
            "-Y",
            "tls.handshake.type == 1",
            "-T",
            "fields",
            "-e",
            "tls.handshake.extensions_server_name");
    assertEquals("example.com", sni.strip());
  }

  private static String tshark(File file, String... args) throws Exception {
    Process p = Tshark.command(file, args).start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(p.waitFor(30, TimeUnit.SECONDS));
    assertEquals(
        new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8), 0, p.exitValue());
    return out;
  }

  private static String get(String url) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    connection.setRequestProperty("Connection", "close");
    try (InputStream in = connection.getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } finally {
      connection.disconnect();
    }
  }

  private record Block(int type, byte[] body) {}

  /** A minimal pcapng reader: each block's type and body, its two lengths checked. */
  private static List<Block> read(File file) throws IOException {
    ByteBuffer in =
        ByteBuffer.wrap(Files.readAllBytes(file.toPath())).order(ByteOrder.LITTLE_ENDIAN);
    List<Block> blocks = new ArrayList<>();
    while (in.remaining() > 0) {
      int start = in.position();
      int type = in.getInt();
      int length = in.getInt();
      assertEquals(0, length % 4);
      byte[] body = new byte[length - 12];
      in.get(body);
      assertEquals(length, in.getInt());
      assertEquals(start + length, in.position());
      blocks.add(new Block(type, body));
    }
    return blocks;
  }
}
