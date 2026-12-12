package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.junit.Test;

/** {@link NetworkLogcat}'s lines, in {@code HttpLoggingInterceptor}'s format. */
public class NetworkLogcatTest {

  private static HttpExchange post() {
    byte[] body = "{\"q\":1}".getBytes(StandardCharsets.UTF_8);
    return new HttpExchange(
        1,
        0,
        0,
        "POST",
        "https://api.example.com/items",
        List.of(
            new HttpExchange.Header("Content-Type", "application/json"),
            new HttpExchange.Header("Authorization", "Bearer secret")),
        "application/json",
        body,
        body.length,
        null,
        null);
  }

  private static HttpExchange answered(HttpExchange e, byte[] body, String... headers) {
    List<HttpExchange.Header> list = new java.util.ArrayList<>();
    for (int i = 0; i < headers.length; i += 2) {
      list.add(new HttpExchange.Header(headers[i], headers[i + 1]));
    }
    e.responded(5_000_000, "h2", 201, "", list, "application/json");
    e.received(body, 0, body.length, body.length);
    e.finish(84_000_000, null);
    return e;
  }

  @Test
  public void basicIsOneLineEachWay() {
    HttpExchange e = answered(post(), "{\"id\":7}".getBytes(StandardCharsets.UTF_8));

    assertEquals(
        List.of(
            "--> POST https://api.example.com/items h2 (7-byte body)",
            "<-- 201 https://api.example.com/items (84ms, 8-byte body)"),
        NetworkLogcat.format(e, NetworkLogcat.Level.BASIC));
  }

  @Test
  public void headersRedactCredentials() {
    HttpExchange e =
        answered(post(), new byte[0], "Set-Cookie", "session=abc", "Content-Length", "0");

    assertEquals(
        List.of(
            "--> POST https://api.example.com/items h2",
            "Content-Type: application/json",
            "Authorization: ██",
            "--> END POST",
            "<-- 201 https://api.example.com/items (84ms)",
            "Set-Cookie: ██",
            "Content-Length: 0",
            "<-- END HTTP"),
        NetworkLogcat.format(e, NetworkLogcat.Level.HEADERS));
  }

  @Test
  public void bodyDecodesGzip() throws Exception {
    ByteArrayOutputStream gz = new ByteArrayOutputStream();
    try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
      out.write("{\"id\":7}".getBytes(StandardCharsets.UTF_8));
    }
    HttpExchange e = answered(post(), gz.toByteArray(), "Content-Encoding", "gzip");

    List<String> lines = NetworkLogcat.format(e, NetworkLogcat.Level.BODY);

    assertEquals("", lines.get(3));
    assertEquals("{\"q\":1}", lines.get(4));
    assertEquals("--> END POST (7-byte body)", lines.get(5));
    assertEquals("{\"id\":7}", lines.get(lines.size() - 2));
    assertTrue(
        lines.get(lines.size() - 1),
        lines.get(lines.size() - 1)
            .matches("<-- END HTTP \\(84ms, 8-byte, \\d+-gzipped-byte body\\)"));
  }

  @Test
  public void aFailedCallSaysWhy() {
    HttpExchange e = post();
    e.finish(10_000_000, "java.net.ConnectException: refused");

    assertEquals(
        List.of(
            "--> POST https://api.example.com/items (7-byte body)",
            "<-- HTTP FAILED: java.net.ConnectException: refused"),
        NetworkLogcat.format(e, NetworkLogcat.Level.BASIC));
  }

  @Test
  public void longMessagesSplitAtLineBreaks() {
    String line = "x".repeat(3000);
    List<String> chunks = NetworkLogcat.chunks(line + "\n" + line);

    assertEquals(List.of(line, line), chunks);
    assertEquals(3, NetworkLogcat.chunks("y".repeat(9000)).size());
  }

  @Test
  public void levelsParseAsTheFlagSpellsThem() {
    assertEquals(NetworkLogcat.Level.HEADERS, NetworkLogcat.Level.parse("headers"));
    assertEquals("body", NetworkLogcat.Level.BODY.id());
    assertThrows(IllegalArgumentException.class, () -> NetworkLogcat.Level.parse("verbose"));
  }
}
