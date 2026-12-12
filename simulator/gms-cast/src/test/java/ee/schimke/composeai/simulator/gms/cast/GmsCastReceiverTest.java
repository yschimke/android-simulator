package ee.schimke.composeai.simulator.gms.cast;

import static org.junit.Assert.assertEquals;

import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaMetadata;
import com.sun.net.httpserver.HttpServer;
import ee.schimke.composeai.simulator.PlayServices;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The engine with the fetching receiver: what the app asks for while the receiver still loads. */
public class GmsCastReceiverTest {

  /** The main thread's queue: the receiver posts to it from its own thread. */
  private final Queue<Runnable> main = new ConcurrentLinkedQueue<>();

  private final Map<String, byte[]> bodies = new ConcurrentHashMap<>();
  private final ClassLoader loader = getClass().getClassLoader();
  private HttpServer server;
  private GmsCast cast;

  @Before
  public void setUp() throws Exception {
    PlayServices.set(PlayServices.State.INSTALLED);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = bodies.get(exchange.getRequestURI().getPath());
          exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
          if (body == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
          }
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          } catch (IOException closedEarly) {
            // The receiver reads only what it needs.
          }
        });
    server.start();
    cast = GmsCast.installForTest(main::add);
    cast.command(new JSONObject().put("action", "receiver").put("fetch", true));
    cast.connect(null, loader);
    drain();
  }

  @After
  public void tearDown() {
    GmsCast.resetCurrent();
    server.stop(0);
  }

  private void drain() {
    Runnable task;
    while ((task = main.poll()) != null) task.run();
  }

  /** Runs the main thread's queue until [condition] holds. */
  private void runUntil(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out");
      drain();
      Thread.sleep(20);
    }
  }

  private static byte[] box(String type) {
    byte[] b = new byte[64];
    b[3] = 64;
    System.arraycopy(type.getBytes(StandardCharsets.ISO_8859_1), 0, b, 4, 4);
    return b;
  }

  /** A three-segment VOD whose {@code MediaInfo} gives no duration: only the playlist knows it. */
  private MediaInfo vod() {
    StringBuilder m3u8 =
        new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MAP:URI=\"init.mp4\"\n");
    for (int i = 0; i < 3; i++) {
      m3u8.append("#EXTINF:2.0,\nf").append(i).append(".m4s\n");
      bodies.put("/h/f" + i + ".m4s", box("moof"));
    }
    m3u8.append("#EXT-X-ENDLIST\n");
    bodies.put("/h/v.m3u8", m3u8.toString().getBytes(StandardCharsets.UTF_8));
    bodies.put("/h/init.mp4", box("ftyp"));
    String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/h/v.m3u8";
    return new MediaInfo(url, 0L, new MediaMetadata());
  }

  @Test
  public void pauseWhileLoadingStillTakesTheLoadedDuration() throws Exception {
    cast.loadMedia(vod(), true, 0L, loader);
    assertEquals(GmsCast.PLAYER_STATE_LOADING, cast.getPlayerState());

    cast.pauseMedia(loader);
    assertEquals(GmsCast.PLAYER_STATE_LOADING, cast.getPlayerState());

    runUntil(() -> cast.getPlayerState() != GmsCast.PLAYER_STATE_LOADING);
    assertEquals(GmsCast.PLAYER_STATE_PAUSED, cast.getPlayerState());
    assertEquals(6_000L, cast.getStreamDuration());
  }

  @Test
  public void playAndSeekWhileLoadingApplyOnceLoaded() throws Exception {
    cast.loadMedia(vod(), false, 0L, loader);
    cast.seekMedia(3_000L, GmsCast.RESUME_STATE_PLAY, loader);
    assertEquals(GmsCast.PLAYER_STATE_LOADING, cast.getPlayerState());

    runUntil(() -> cast.getPlayerState() != GmsCast.PLAYER_STATE_LOADING);
    assertEquals(GmsCast.PLAYER_STATE_PLAYING, cast.getPlayerState());
    assertEquals(3_000L, cast.getApproximateStreamPosition());
    assertEquals(6_000L, cast.getStreamDuration());
  }
}
