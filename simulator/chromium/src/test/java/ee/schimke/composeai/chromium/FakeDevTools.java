package ee.schimke.composeai.chromium;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;
import org.json.JSONObject;

/**
 * A DevTools endpoint of one connection, for {@link Cdp}'s tests: a WebSocket server (RFC 6455, text
 * frames only) whose {@link Script} answers each command the client sends.
 */
final class FakeDevTools implements AutoCloseable {

  /** What the browser does with a command; it may {@link #send} events and answers. */
  interface Script {
    void command(FakeDevTools browser, JSONObject command) throws Exception;
  }

  private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

  private final ServerSocket server;
  private final Script script;
  private final Thread thread;
  private volatile Socket socket;
  private volatile OutputStream out;

  FakeDevTools(Script script) throws IOException {
    this.server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    this.script = script;
    this.thread = new Thread(this::serve, "fake-devtools");
    thread.setDaemon(true);
    thread.start();
  }

  String url() {
    return "ws://127.0.0.1:" + server.getLocalPort() + "/devtools/browser/fake";
  }

  /** Sends [message] to the client. */
  synchronized void send(JSONObject message) throws IOException {
    byte[] payload = message.toString().getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream frame = new ByteArrayOutputStream();
    frame.write(0x81);
    if (payload.length < 126) {
      frame.write(payload.length);
    } else if (payload.length < 65536) {
      frame.write(126);
      frame.write(payload.length >> 8);
      frame.write(payload.length & 0xff);
    } else {
      frame.write(127);
      for (int shift = 56; shift >= 0; shift -= 8) frame.write((int) ((long) payload.length >> shift));
    }
    frame.write(payload);
    out.write(frame.toByteArray());
    out.flush();
  }

  /** Drops the connection, as a browser that quits does. */
  void hangUp() throws IOException {
    Socket now = socket;
    if (now != null) now.close();
  }

  @Override
  public void close() throws IOException {
    hangUp();
    server.close();
  }

  private void serve() {
    try (Socket accepted = server.accept()) {
      socket = accepted;
      InputStream in = accepted.getInputStream();
      out = accepted.getOutputStream();
      handshake(in);
      while (true) {
        String text = readText(in);
        if (text == null) return;
        script.command(this, new JSONObject(text));
      }
    } catch (Exception e) {
      // The test is over, or the client went.
    }
  }

  private void handshake(InputStream in) throws Exception {
    String key = null;
    StringBuilder line = new StringBuilder();
    int previous = -1;
    while (true) {
      int c = in.read();
      if (c < 0) throw new IOException("no handshake");
      if (c == '\n' && previous == '\r') {
        String header = line.toString().trim();
        line.setLength(0);
        if (header.isEmpty()) break;
        if (header.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
          key = header.substring(header.indexOf(':') + 1).trim();
        }
      } else if (c != '\r') {
        line.append((char) c);
      }
      previous = c;
    }
    String accept =
        Base64.getEncoder()
            .encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
    String response =
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: "
            + accept
            + "\r\n\r\n";
    synchronized (this) {
      out.write(response.getBytes(StandardCharsets.US_ASCII));
      out.flush();
    }
  }

  /** The next text message, or null when the client closed. */
  private static String readText(InputStream in) throws IOException {
    ByteArrayOutputStream message = new ByteArrayOutputStream();
    while (true) {
      int first = in.read();
      if (first < 0) return null;
      int second = in.read();
      int opcode = first & 0x0f;
      long length = second & 0x7f;
      if (length == 126) {
        length = (in.read() << 8) | in.read();
      } else if (length == 127) {
        length = 0;
        for (int i = 0; i < 8; i++) length = (length << 8) | in.read();
      }
      byte[] mask = (second & 0x80) != 0 ? in.readNBytes(4) : null;
      byte[] payload = in.readNBytes((int) length);
      if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
      if (opcode == 8) return null;
      if (opcode == 9 || opcode == 10) continue;
      message.write(payload);
      if ((first & 0x80) != 0) return message.toString(StandardCharsets.UTF_8);
    }
  }
}
