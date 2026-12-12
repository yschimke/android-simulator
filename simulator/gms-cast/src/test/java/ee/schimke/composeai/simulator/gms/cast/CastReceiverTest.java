package ee.schimke.composeai.simulator.gms.cast;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The receiver's fetch, against a sender's HTTP server on the loopback interface. */
public class CastReceiverTest {

  /** A sender: paths to bodies, each with its content type and whether it sends CORS headers. */
  private HttpServer server;

  private final Map<String, byte[]> bodies = new ConcurrentHashMap<>();
  private final Set<String> noCors = ConcurrentHashMap.newKeySet();
  private final Map<String, String> corsOrigin = new ConcurrentHashMap<>();
  private final Map<String, String> redirects = new ConcurrentHashMap<>();
  private final List<String> requested = new CopyOnWriteArrayList<>();
  private final AtomicLong playhead = new AtomicLong();
  private final Events events = new Events();
  private CastReceiver receiver;

  @Before
  public void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          requested.add(path);
          byte[] body = bodies.get(path);
          if (!noCors.contains(path)) {
            exchange.getResponseHeaders().add("Access-Control-Allow-Origin", corsOrigin.getOrDefault(path, "*"));
          }
          String location = redirects.get(path);
          if (location != null) {
            exchange.getResponseHeaders().add("Location", location);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
          }
          if (body == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
          }
          String range = exchange.getRequestHeaders().getFirst("Range");
          int from = 0;
          if (range != null && range.startsWith("bytes=")) {
            from = Integer.parseInt(range.substring(6, range.indexOf('-')));
            exchange
                .getResponseHeaders()
                .add("Content-Range", "bytes " + from + "-" + (body.length - 1) + "/" + body.length);
            exchange.sendResponseHeaders(206, body.length - from);
          } else {
            exchange.sendResponseHeaders(200, body.length);
          }
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body, from, body.length - from);
          } catch (IOException closedEarly) {
            // The receiver reads only what it needs.
          }
        });
    server.start();
  }

  @After
  public void tearDown() {
    if (receiver != null) receiver.cancel();
    server.stop(0);
  }

  /** The sender's URL for [path], at its simulated Wi-Fi address. */
  private String url(String path) {
    return "http://192.168.1.23:" + server.getAddress().getPort() + path;
  }

  private void start(String path, String contentType, String segmentFormat, long startMs) {
    receiver =
        new CastReceiver(
            new CastReceiver.Request(
                url(path), contentType, segmentFormat, segmentFormat, false, 0L, startMs),
            events,
            playhead::get,
            Set.of("192.168.1.23"),
            4_000L);
    receiver.start();
  }

  private static byte[] fmp4(String box, int size) {
    byte[] b = new byte[size];
    b[3] = (byte) size;
    System.arraycopy(box.getBytes(StandardCharsets.ISO_8859_1), 0, b, 4, 4);
    return b;
  }

  private static byte[] ts(int packets) {
    byte[] b = new byte[188 * packets];
    for (int i = 0; i < packets; i++) b[i * 188] = 0x47;
    return b;
  }

  private void playlist(String path, String text) {
    bodies.put(path, text.getBytes(StandardCharsets.UTF_8));
  }

  private void fmp4Vod(int segments, boolean ended) {
    StringBuilder m3u8 =
        new StringBuilder(
            "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:EVENT\n"
                + "#EXT-X-MAP:URI=\"init.mp4\"\n");
    for (int i = 0; i < segments; i++) {
      m3u8.append("#EXTINF:2.000,\nf").append(i).append(".m4s\n");
      bodies.put("/h/f" + i + ".m4s", fmp4("moof", 64));
    }
    if (ended) m3u8.append("#EXT-X-ENDLIST\n");
    playlist("/h/v.m3u8", m3u8.toString());
    bodies.put("/h/init.mp4", fmp4("ftyp", 32));
  }

  @Test
  public void hlsLoadsFromTheSendersAddressAndFetchesAheadOfThePlayhead() throws Exception {
    fmp4Vod(5, true);
    start("/h/v.m3u8", "application/x-mpegurl", "fmp4", 0L);

    Events.Call loaded = events.await("loaded");
    assertEquals(0L, loaded.startMs);
    assertEquals(10_000L, loaded.durationMs);
    // Two segments to start; the rest as the playhead moves.
    assertTrue(requested.contains("/h/init.mp4"));
    assertTrue(requested.contains("/h/f1.m4s"));
    playhead.set(9_000L);
    events.waitFor(
        () -> {
          try {
            return receiver.describe().getInt("segments") == 5;
          } catch (org.json.JSONException e) {
            throw new AssertionError(e);
          }
        });
    JSONObject state = receiver.describe();
    assertEquals("hls", state.getString("kind"));
    assertEquals(10_000L, state.getLong("bufferedMs"));
    assertNull(events.find("failed"));
  }

  @Test
  public void masterPlaylistFollowsItsFirstVariant() throws Exception {
    fmp4Vod(2, true);
    playlist(
        "/master.m3u8",
        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720\nh/v.m3u8\n");
    start("/master.m3u8", "application/vnd.apple.mpegurl", "fmp4", -1L);
    events.await("loaded");
    assertEquals(url("/h/v.m3u8"), receiver.describe().getString("variant"));
  }

  @Test
  public void playlistWithoutCorsFails() throws Exception {
    fmp4Vod(2, true);
    noCors.add("/h/v.m3u8");
    start("/h/v.m3u8", "application/x-mpegurl", "fmp4", 0L);
    String reason = events.await("failed").reason;
    assertTrue(reason, reason.contains("Access-Control-Allow-Origin"));
  }

  @Test
  public void redirectedPlaylistResolvesItsSegmentsAgainstWhereItWent() throws Exception {
    fmp4Vod(2, true);
    redirects.put("/old/v.m3u8", "/h/v.m3u8");
    start("/old/v.m3u8", "application/x-mpegurl", "fmp4", 0L);
    events.await("loaded");
    assertTrue(requested.contains("/h/init.mp4"));
    assertTrue(requested.contains("/h/f0.m4s"));
    assertTrue(!requested.contains("/old/f0.m4s"));
    // The redirect is reported at the sender's address, as the receiver saw it.
    JSONObject first = receiver.describe().getJSONArray("log").getJSONObject(0);
    assertEquals(url("/h/v.m3u8"), first.getString("redirectedTo"));
  }

  @Test
  public void redirectedVariantReloadsFromWhereItWent() throws Exception {
    fmp4Vod(2, false);
    redirects.put("/v/media.m3u8", "/h/v.m3u8");
    playlist("/master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nv/media.m3u8\n");
    start("/master.m3u8", "application/x-mpegurl", "fmp4", 0L);
    events.await("loaded");
    fmp4Vod(3, true);
    playhead.set(5_000L);
    events.waitFor(() -> requested.contains("/h/f2.m4s"));
    assertNull(events.find("failed"));
  }

  @Test
  public void corsForAnotherOriginFails() throws Exception {
    fmp4Vod(2, true);
    corsOrigin.put("/h/v.m3u8", "https://example.com");
    start("/h/v.m3u8", "application/x-mpegurl", "fmp4", 0L);
    String reason = events.await("failed").reason;
    assertTrue(reason, reason.contains("is https://example.com, not * or https://www.gstatic.com"));
  }

  @Test
  public void allowsTheReceiversOriginOrAnyOrigin() {
    assertTrue(CastReceiver.allowsReceiver("*"));
    assertTrue(CastReceiver.allowsReceiver(" https://www.gstatic.com "));
    assertTrue(!CastReceiver.allowsReceiver("null"));
    assertTrue(!CastReceiver.allowsReceiver("https://example.com"));
  }

  @Test
  public void segmentsOfAnotherFormatThanDeclaredFail() throws Exception {
    playlist(
        "/live.m3u8",
        "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\ns0.ts\n#EXTINF:2.0,\ns1.ts\n#EXT-X-ENDLIST\n");
    bodies.put("/s0.ts", ts(4));
    bodies.put("/s1.ts", ts(4));
    start("/live.m3u8", "application/x-mpegurl", "fmp4", 0L);
    String reason = events.await("failed").reason;
    assertTrue(reason, reason.contains("is MPEG-TS"));
  }

  @Test
  public void missingSegmentFails() throws Exception {
    fmp4Vod(2, true);
    bodies.remove("/h/f0.m4s");
    start("/h/v.m3u8", "application/x-mpegurl", "fmp4", 0L);
    String reason = events.await("failed").reason;
    assertTrue(reason, reason.contains("HTTP 404"));
  }

  @Test
  public void growingPlaylistBuffersUntilTheNextSegmentArrives() throws Exception {
    fmp4Vod(2, false);
    start("/h/v.m3u8", "application/x-mpegurl", "fmp4", 0L);
    events.await("loaded");
    playhead.set(4_500L);
    assertEquals(Boolean.TRUE, events.await("buffering").stalled);
    events.calls.clear();
    fmp4Vod(4, true);
    assertEquals(Boolean.FALSE, events.await("buffering").stalled);
    assertEquals(8_000L, events.await("duration").durationMs);
  }

  @Test
  public void liveStreamJoinsThreeSegmentsFromTheEnd() throws Exception {
    StringBuilder m3u8 = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n");
    for (int i = 10; i < 16; i++) {
      m3u8.append("#EXTINF:2.0,\nl").append(i).append(".ts\n");
      bodies.put("/l" + i + ".ts", ts(2));
    }
    playlist("/live.m3u8", m3u8.toString());
    start("/live.m3u8", "application/x-mpegurl", "ts", -1L);
    Events.Call loaded = events.await("loaded");
    assertEquals(6_000L, loaded.startMs);
    assertTrue(requested.contains("/l13.ts"));
    assertTrue(!requested.contains("/l12.ts"));
  }

  @Test
  public void progressiveMp4IsSniffedWithARange() throws Exception {
    bodies.put("/movie.mp4", fmp4("ftyp", 4096));
    start("/movie.mp4", "video/mp4", null, -1L);
    events.await("loaded");
    assertEquals("progressive", receiver.describe().getString("kind"));
    assertEquals("bytes=0-", receiver.describe().getJSONArray("log").getJSONObject(0).getString("range"));
  }

  @Test
  public void progressiveThatIsNotMediaFails() throws Exception {
    bodies.put("/movie.mp4", "<html>Not found</html>".getBytes(StandardCharsets.UTF_8));
    start("/movie.mp4", "video/mp4", null, -1L);
    String reason = events.await("failed").reason;
    assertTrue(reason, reason.startsWith("Not media"));
  }

  @Test
  public void unreachableSenderFails() throws Exception {
    server.stop(0);
    start("/h/v.m3u8", "application/x-mpegurl", "fmp4", 0L);
    String reason = events.await("failed").reason;
    assertTrue(reason, reason.startsWith("Could not fetch"));
  }

  @Test
  public void sniffsContainers() {
    assertEquals("mp4", CastReceiver.sniff(fmp4("ftyp", 16)));
    assertEquals("ts", CastReceiver.sniff(ts(2)));
    assertEquals("webm", CastReceiver.sniff(new byte[] {0x1a, 0x45, (byte) 0xdf, (byte) 0xa3}));
    assertNull(CastReceiver.sniff("<html>".getBytes(StandardCharsets.UTF_8)));
  }

  /** The receiver's calls to the engine, in order. */
  private static final class Events implements CastReceiver.Listener {
    static final class Call {
      final String name;
      long startMs;
      long durationMs;
      Boolean stalled;
      String reason;

      Call(String name) {
        this.name = name;
      }
    }

    final List<Call> calls = new CopyOnWriteArrayList<>();

    @Override
    public void loaded(CastReceiver r, long startMs, long durationMs, boolean live) {
      Call c = new Call("loaded");
      c.startMs = startMs;
      c.durationMs = durationMs;
      calls.add(c);
    }

    @Override
    public void buffering(CastReceiver r, boolean stalled) {
      Call c = new Call("buffering");
      c.stalled = stalled;
      calls.add(c);
    }

    @Override
    public void duration(CastReceiver r, long durationMs) {
      Call c = new Call("duration");
      c.durationMs = durationMs;
      calls.add(c);
    }

    @Override
    public void failed(CastReceiver r, String reason) {
      Call c = new Call("failed");
      c.reason = reason;
      calls.add(c);
    }

    Call find(String name) {
      for (Call c : calls) if (c.name.equals(name)) return c;
      return null;
    }

    Call await(String name) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() < deadline) {
        Call c = find(name);
        if (c != null) return c;
        Thread.sleep(20);
      }
      throw new AssertionError("no " + name + " call; got " + calls.size() + " calls");
    }

    void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!condition.getAsBoolean()) {
        if (System.nanoTime() > deadline) throw new AssertionError("timed out");
        Thread.sleep(20);
      }
    }
  }

  static {
    assertNotNull(CastReceiver.ORIGIN);
  }
}
