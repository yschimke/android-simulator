package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.stream.ImageInputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Node;

public class FrameCaptureTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  /** A 4×4 screen the test changes, with a clock that moves 16 ms a tick. */
  private static final class FakeDevice implements FrameCapture.Device {
    int[] pixels = new int[16];
    List<RedrawReport.UiNode> nodes = new ArrayList<>();
    long uptime = 10_000;
    long wall = 0;
    final List<String> acted = new ArrayList<>();
    final List<String[]> logs = new ArrayList<>();
    Runnable onAct = () -> {};
    long busyUntil;

    @Override
    public FrameCapture.Shot shot() {
      return new FrameCapture.Shot(pixels.clone(), 4, 4);
    }

    @Override
    public List<RedrawReport.UiNode> nodes() {
      return new ArrayList<>(nodes);
    }

    @Override
    public JSONObject act(String name, JSONObject payload) throws Exception {
      acted.add(name + " " + payload);
      onAct.run();
      return new JSONObject().put("ok", true);
    }

    @Override
    public long busyUntil() {
      return Math.max(uptime, busyUntil);
    }

    @Override
    public long clockFloorMillis() {
      return wall / 1_000_000 - uptime;
    }

    @Override
    public boolean changesUi(String name, JSONObject payload) {
      return !name.equals("ping");
    }

    @Override
    public long uptimeMillis() {
      return uptime;
    }

    @Override
    public long wallNanos() {
      return wall;
    }

    @Override
    public long wallEpochMillis() {
      return 1_765_000_000_000L + wall / 1_000_000;
    }

    @Override
    public boolean uiBusy() {
      return false;
    }

    @Override
    public List<String[]> newLogs() {
      List<String[]> out = new ArrayList<>(logs);
      logs.clear();
      return out;
    }

    void advance(long ms) {
      uptime += ms;
      wall += ms * 1_000_000L;
    }
  }

  private static RedrawReport.UiNode node(String key, String text, String tag, int bottom) {
    return new RedrawReport.UiNode(key, "compose", 0, 0, 4, bottom, text, null, tag, null);
  }

  /** Ticks until the capture ends, running [script] at the given tick before it. */
  private static JSONObject run(FrameCapture capture, FakeDevice device, Runnable... script)
      throws Exception {
    for (int tick = 0; tick < 10_000; tick++) {
      device.advance(capture.pollMs);
      if (tick < script.length) script[tick].run();
      if (capture.tick()) return capture.finish();
    }
    throw new AssertionError("never ended");
  }

  @Test
  public void keepsOnlyChangedFramesAndReportsASwapUntilIdle() throws Exception {
    FakeDevice device = new FakeDevice();
    device.nodes.add(node("list", "droidcon London 2026", null, 2));
    device.onAct =
        () -> {
          // The tap opens the sessions screen.
          Arrays.fill(device.pixels, 0xFF0000FF);
          device.nodes.clear();
          device.nodes.add(node("h1", "Bookmarked Sessions", null, 2));
        };
    File dir = tmp.newFolder("capture");
    JSONObject request =
        new JSONObject()
            .put("start", new JSONObject().put("tap", new JSONObject().put("text", "droidcon")))
            .put("until", "idle")
            .put("quietMs", 200);
    FrameCapture capture = FrameCapture.start(request, dir, device);

    Runnable nothing = () -> {};
    JSONObject result =
        run(
            capture,
            device,
            nothing,
            nothing,
            nothing,
            () -> {
              // Three frames later, with no input: the design replaces the header.
              device.pixels[0] = 0xFFFF0000;
              device.nodes.clear();
              device.nodes.add(node("h2", null, "livery:section:bookmarks", 3));
              device.nodes.add(node("h3", "Bookmarked", null, 2));
            });

    assertEquals("idle", result.getString("stoppedBy"));
    assertEquals(List.of("tap {\"text\":\"droidcon\"}"), device.acted);
    // Before, after the tap, after the swap: the still ticks between are left out.
    assertEquals(3, result.getInt("frames"));
    JSONArray frames = result.getJSONArray("frameList");
    assertEquals("start", frames.getJSONObject(0).getString("after"));
    JSONObject opened = frames.getJSONObject(1);
    assertTrue(opened.getBoolean("afterInput"));
    assertEquals(16, opened.getLong("changedPixels"));
    assertEquals(16, opened.getLong("sinceStartMs"));
    assertEquals(16, opened.getLong("wallMs"));
    JSONObject swapped = frames.getJSONObject(2);
    assertFalse(swapped.getBoolean("afterInput"));
    assertEquals(1, swapped.getLong("changedPixels"));
    assertArrayEquals(
        new int[] {0, 0, 1, 1},
        new int[] {
          swapped.getJSONArray("region").getInt(0),
          swapped.getJSONArray("region").getInt(1),
          swapped.getJSONArray("region").getInt(2),
          swapped.getJSONArray("region").getInt(3)
        });
    assertEquals(1, swapped.getInt("swaps"));
    JSONObject swap = result.getJSONArray("swaps").getJSONObject(0);
    assertEquals(2, swap.getInt("frame"));
    assertEquals("Bookmarked Sessions", swap.getJSONObject("before").getString("text"));
    assertEquals(
        "livery:section:bookmarks", swap.getJSONObject("within").getString("testTag"));
    JSONObject clock = result.getJSONObject("clock");
    assertEquals(clock.getLong("uptimeMs"), clock.getLong("wallMs"));

    // Files: the frames, the contact sheet, and capture.json with each frame's node changes.
    for (int i = 0; i < 3; i++) assertTrue(new File(dir, "frame-00" + i + ".png").isFile());
    assertNotNull(ImageIO.read(new File(dir, "contact-sheet.png")));
    JSONObject saved =
        new JSONObject(Files.readString(new File(dir, "capture.json").toPath()));
    assertEquals(FrameCapture.SCHEMA, saved.getString("schema"));
    assertEquals(
        1,
        saved
            .getJSONArray("frameList")
            .getJSONObject(2)
            .getJSONObject("redraw")
            .getJSONArray("swaps")
            .length());
    // Each PNG carries its frame's metadata.
    assertTrue(pngText(new File(dir, "frame-002.png")).contains("\"index\":2"));
  }

  @Test
  public void endsAtALogLine() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put(
                "until",
                new JSONObject()
                    .put(
                        "log",
                        new JSONObject().put("tag", "Livery").put("message", "warm-catalog")));
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("log"), device);

    JSONObject result =
        run(
            capture,
            device,
            () -> device.logs.add(new String[] {"Other", "warm-catalog"}),
            () -> device.logs.add(new String[] {"Livery", "warm-catalog done"}));

    assertEquals("log", result.getString("stoppedBy"));
    assertEquals("warm-catalog done", result.getJSONObject("log").getString("message"));
    assertEquals(32, result.getJSONObject("log").getLong("sinceStartMs"));
  }

  @Test
  public void runsThenActionsEachTimeItIsIdle() throws Exception {
    FakeDevice device = new FakeDevice();
    device.onAct = () -> device.pixels[device.acted.size()] = 0xFF000000 | device.acted.size();
    JSONObject request =
        new JSONObject()
            .put("start", new JSONObject().put("cmd", "tap").put("x", 1).put("y", 1))
            .put(
                "until",
                new JSONObject()
                    .put("then", new JSONArray().put("back").put(new JSONObject().put("key", "HOME"))))
            .put("quietMs", 100)
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("then"), device);

    JSONObject result = run(capture, device);

    assertEquals("idle", result.getString("stoppedBy"));
    JSONArray actions = result.getJSONArray("actions");
    assertEquals(3, actions.length());
    assertTrue(actions.getJSONObject(0).getString("action").startsWith("tap {"));
    assertTrue(actions.getJSONObject(0).getString("action").contains("\"x\":1"));
    assertEquals("back", actions.getJSONObject(1).getString("action"));
    assertEquals("key {\"key\":\"HOME\"}", actions.getJSONObject(2).getString("action"));
    assertEquals(3, device.acted.size());
    assertEquals(4, result.getInt("frames"));
    assertFalse(result.has("contactSheet"));
  }

  @Test
  public void endsAtItsTimeLimitAndHonoursTheThreshold() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put("until", new JSONObject().put("ms", 160))
            .put("threshold", 0.1)
            .put("semantics", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("ms"), device);

    JSONObject result =
        run(
            capture,
            device,
            // 1 of 16 pixels: under the 10% threshold, not a frame.
            () -> device.pixels[0] = 1,
            // 2 of 16: over it.
            () -> {
              device.pixels[1] = 1;
              device.pixels[2] = 1;
            });

    assertEquals("ms", result.getString("stoppedBy"));
    assertEquals(2, result.getInt("frames"));
  }

  @Test
  public void toleranceIgnoresSmallChannelChanges() {
    FrameCapture.Shot a = new FrameCapture.Shot(new int[] {0xFF101010, 0xFF101010}, 2, 1);
    FrameCapture.Shot b = new FrameCapture.Shot(new int[] {0xFF121212, 0xFF501010}, 2, 1);
    assertEquals(2, FrameCapture.diff(a, b, 0)[0]);
    assertEquals(1, FrameCapture.diff(a, b, 4)[0]);
    assertEquals(1, FrameCapture.diff(a, b, 4)[1]);
  }

  @Test
  public void startActionsAcceptEveryForm() throws Exception {
    assertEquals(0, FrameCapture.actions("now").size());
    assertEquals(0, FrameCapture.actions(null).size());
    assertEquals("back", FrameCapture.actions("back").get(0).getString("cmd"));
    assertEquals(
        2,
        FrameCapture.actions(
                new JSONArray()
                    .put(new JSONObject().put("tap", new JSONObject().put("text", "a")))
                    .put(new JSONObject().put("cmd", "back")))
            .size());
  }

  @Test
  public void aWaitHoldsTheNextActionWhileTheCaptureSamples() throws Exception {
    FakeDevice device = new FakeDevice();
    device.onAct = () -> device.pixels[device.acted.size()] = 0xFF000000 | device.acted.size();
    JSONObject request =
        new JSONObject()
            .put(
                "start",
                new JSONArray()
                    .put(new JSONObject().put("cmd", "tap").put("x", 1).put("y", 1))
                    .put(new JSONObject().put("wait", new JSONObject().put("ms", 100)))
                    .put(new JSONObject().put("cmd", "key").put("key", "BACK")))
            .put("until", new JSONObject().put("ms", 300))
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("wait"), device);

    // The tap runs at once; the key waits for the wait.
    assertEquals(1, device.acted.size());
    JSONObject result = run(capture, device);

    assertEquals("ms", result.getString("stoppedBy"));
    JSONArray actions = result.getJSONArray("actions");
    assertEquals(3, actions.length());
    assertEquals(100, actions.getJSONObject(1).getLong("waitMs"));
    long tapAt = actions.getJSONObject(0).getLong("sinceStartMs");
    long keyAt = actions.getJSONObject(2).getLong("sinceStartMs");
    assertTrue("key at " + keyAt, keyAt - tapAt >= 100);
    // The wait is not sent to the device.
    assertEquals(2, device.acted.size());
  }

  @Test
  public void aTimeLimitEndsTheCaptureBeforeAnyThenAction() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put(
                "until",
                new JSONArray()
                    .put(new JSONObject().put("then", new JSONArray().put("back")))
                    .put(new JSONObject().put("ms", 50)))
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("thenms"), device);

    JSONObject result = run(capture, device);

    assertEquals("ms", result.getString("stoppedBy"));
    assertEquals(List.of(), device.acted);
  }

  @Test
  public void anyOfSeveralLogLinesEndsTheCapture() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put(
                "until",
                new JSONArray()
                    .put(new JSONObject().put("log", new JSONObject().put("tag", "Ready")))
                    .put(new JSONObject().put("log", new JSONObject().put("tag", "Error"))))
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("logs"), device);

    JSONObject result =
        run(capture, device, () -> device.logs.add(new String[] {"Ready", "loaded"}));

    assertEquals("log", result.getString("stoppedBy"));
    assertEquals("Ready", result.getJSONObject("log").getString("tag"));
  }

  @Test
  public void aReadOnlyActionIsNotInput() throws Exception {
    FakeDevice device = new FakeDevice();
    device.nodes.add(node("h1", "Bookmarked Sessions", null, 2));
    JSONObject request =
        new JSONObject()
            .put("start", "ping")
            .put("until", new JSONObject().put("ms", 64))
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("ping"), device);

    JSONObject result =
        run(
            capture,
            device,
            () -> {
              device.pixels[0] = 0xFFFF0000;
              device.nodes.clear();
              device.nodes.add(node("h2", "Bookmarked", null, 2));
            });

    JSONObject frame = result.getJSONArray("frameList").getJSONObject(1);
    assertFalse(frame.getBoolean("afterInput"));
    assertEquals(1, frame.getInt("swaps"));
  }

  @Test
  public void aGestureUnderWayHoldsTheNextAction() throws Exception {
    FakeDevice device = new FakeDevice();
    // The swipe's moves and up come 300 ms after it starts.
    device.onAct =
        () -> {
          if (device.acted.size() == 1) device.busyUntil = device.uptime + 300;
        };
    JSONObject request =
        new JSONObject()
            .put(
                "start",
                new JSONArray()
                    .put(new JSONObject().put("cmd", "swipe").put("x1", 1))
                    .put(new JSONObject().put("cmd", "tap").put("x", 1).put("y", 1)))
            .put("until", new JSONObject().put("ms", 500))
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("gesture"), device);
    assertEquals(1, device.acted.size());

    JSONObject result = run(capture, device);

    JSONArray actions = result.getJSONArray("actions");
    assertEquals(2, actions.length());
    assertTrue(actions.getJSONObject(1).getLong("sinceStartMs") >= 300);
  }

  @Test
  public void aTimeLimitEndsTheCaptureBeforePendingActions() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put(
                "start",
                new JSONArray()
                    .put(new JSONObject().put("wait", new JSONObject().put("ms", 1000)))
                    .put("back"))
            .put("until", new JSONObject().put("ms", 50))
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("pendingms"), device);

    JSONObject result = run(capture, device);

    assertEquals("ms", result.getString("stoppedBy"));
    assertTrue(result.getJSONObject("clock").getLong("uptimeMs") < 200);
    assertEquals(List.of(), device.acted);
  }

  @Test
  public void idleWaitsForTheLastActionsHold() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put("start", new JSONArray().put(new JSONObject().put("wait", new JSONObject().put("ms", 2000))))
            .put("quietMs", 100)
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("lasthold"), device);

    JSONObject result = run(capture, device);

    assertEquals("idle", result.getString("stoppedBy"));
    assertTrue(result.getJSONObject("clock").getLong("uptimeMs") >= 2000);
  }

  @Test
  public void thenBesideATimeStillRunsWhenIdle() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put("until", new JSONObject().put("then", new JSONArray().put("back")).put("ms", 5000))
            .put("quietMs", 100)
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("thenandms"), device);

    JSONObject result = run(capture, device);

    assertEquals("idle", result.getString("stoppedBy"));
    assertEquals(1, device.acted.size());
  }

  @Test
  public void theEarliestOfSeveralTimesEndsTheCapture() throws Exception {
    FakeDevice device = new FakeDevice();
    JSONObject request =
        new JSONObject()
            .put(
                "until",
                new JSONArray()
                    .put(new JSONObject().put("ms", 50))
                    .put(new JSONObject().put("ms", 5000)))
            .put("contactSheet", false);
    FrameCapture capture = FrameCapture.start(request, tmp.newFolder("twoms"), device);

    JSONObject result = run(capture, device);

    assertEquals("ms", result.getString("stoppedBy"));
    assertTrue(result.getJSONObject("clock").getLong("uptimeMs") < 200);
  }

  private static String pngText(File png) throws Exception {
    try (ImageInputStream in = ImageIO.createImageInputStream(png)) {
      ImageReader reader = ImageIO.getImageReaders(in).next();
      reader.setInput(in);
      IIOMetadata metadata = reader.getImageMetadata(0);
      return text(metadata.getAsTree("javax_imageio_png_1.0"));
    }
  }

  private static String text(Node node) {
    StringBuilder out = new StringBuilder();
    if (node.getAttributes() != null && node.getAttributes().getNamedItem("value") != null) {
      out.append(node.getAttributes().getNamedItem("value").getNodeValue()).append('\n');
    }
    for (Node c = node.getFirstChild(); c != null; c = c.getNextSibling()) out.append(text(c));
    return out.toString();
  }
}
