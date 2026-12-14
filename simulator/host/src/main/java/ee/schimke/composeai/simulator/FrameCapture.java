package ee.schimke.composeai.simulator;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The {@code capture} command: the frames that changed between a start (an action, or now) and an
 * end (the UI idle, a log line, a time, or more actions and then idle), each as a PNG with both
 * clocks' times, the action before it and what changed in its semantics ({@link RedrawReport}), a
 * contact sheet of them all, and the app's trace sections on the same timeline. {@code capture.json}
 * in the output directory holds it all; the command answers the same without each frame's node
 * lists.
 *
 * <p>The simulator samples the screen once per {@link #pollMs} of its clock (a frame, by default)
 * and keeps a frame only when its pixels changed (beyond {@code tolerance} per channel, on more than
 * {@code threshold} of the pixels). It runs on the main thread, between the app's own work, so
 * every frame the app finished drawing is seen. Further commands wait until the capture ends.
 */
final class FrameCapture {

  static final String SCHEMA = "android-simulator-capture/v1";
  static final long DEFAULT_QUIET_MS = 1_000;
  static final long DEFAULT_MAX_MS = 15_000;
  static final long DEFAULT_POLL_MS = 16;
  static final int DEFAULT_MAX_FRAMES = 200;

  /** Trace sections from the framework and Compose's runtime, left out unless {@code trace:"all"}. */
  private static final String[] FRAMEWORK_TRACE =
      new String[] {
        "Compose:", "Recomposer:", "AndroidOwner:", "TextLayout:", "TextStringSimpleNode",
        "Constructing StaticLayout", "Choreographer#", "traversal", "measure", "layout", "draw",
        "Record View#draw()", "RV ", "inflate", "Inflate", "activityStart", "activityResume",
        "activityPause", "activityStop", "activityDestroy", "Lifecycle", "bindApplication",
        "performCreate", "ResourcesManager", "getAllUncoveredSemanticsNodes", "Theme", "obtainStyled"
      };

  /** What the capture needs of the device; {@link Session} supplies the simulator's own. */
  interface Device {
    /** The display's pixels now, ARGB, or null when nothing is on screen. */
    Shot shot();

    /** The nodes on the display now, for the redraw report. */
    List<RedrawReport.UiNode> nodes();

    /** Runs a command, as the control channel would. */
    JSONObject act(String name, JSONObject payload) throws Exception;

    /** Whether the command acts on the UI (a tap, a key), as against reading it (a screenshot). */
    boolean changesUi(String name, JSONObject payload);

    /** The simulator's clock, {@code SystemClock.uptimeMillis()}. */
    long uptimeMillis();

    /** The host's monotonic clock. */
    long wallNanos();

    /** The host's wall clock, milliseconds since the epoch. */
    long wallEpochMillis();

    /**
     * The least the host's monotonic clock (ms) has stood ahead of the simulator's over the session.
     * The simulator's clock stands still through a turn of its main loop and catches up after, so
     * at any one reading it is behind by the turn so far: the least gap is the true one, and it
     * falls only if the simulator's clock runs ahead of real time.
     */
    long clockFloorMillis();

    /**
     * The simulator's uptime by which the commands it has run are done: a swipe's moves and a long
     * press's up are delivered later, on its clock. Now, when nothing is outstanding.
     */
    long busyUntil();

    /** Whether the UI has work due: Compose has changes to apply, or the main looper a message. */
    boolean uiBusy();

    /** Log entries logged since the last call, each {@code {tag, message}}. */
    List<String[]> newLogs();
  }

  record Shot(int[] pixels, int width, int height) {}

  /** An end condition: any one ends the wait. */
  private static final class Until {
    boolean idle;
    long ms = -1;

    /** Log lines that end the capture, any one of them: {@code {tag or null, message or null}}. */
    final List<Object[]> logs = new ArrayList<>();
  }

  private final Device device;
  private final File dir;
  private final long quietMs;
  private final long maxMs;
  final long pollMs;
  private final double threshold;
  private final int tolerance;
  private final int maxFrames;
  private final boolean contactSheet;
  private final int columns;
  private final int thumbWidth;
  private final boolean semantics;
  private final String traceFilter;
  private final JSONObject request;
  private final Until until;
  private final Iterator<JSONObject> then;

  /** Actions still to run, in order; a {@code wait} or a {@code settleMs} holds the next one. */
  private final java.util.ArrayDeque<JSONObject> pending = new java.util.ArrayDeque<>();

  /** The uptime before which the next pending action does not run. */
  private long holdUntil;

  private final long startUptime;
  private final long startWall;
  private final JSONArray frames = new JSONArray();
  private final JSONArray actions = new JSONArray();
  private final JSONArray swaps = new JSONArray();
  private final List<ContactSheet.Cell> cells = new ArrayList<>();
  private final ExecutorService writer =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "capture-writer");
            t.setDaemon(true);
            return t;
          });
  private final List<java.util.concurrent.Future<?>> writes = new ArrayList<>();

  private Shot last;
  private List<RedrawReport.UiNode> lastNodes = List.of();
  private String lastAction = null;
  private boolean inputPending;
  private long lastChangeUptime;
  private long lastActionUptime;
  private final long startFloor;
  private final long startLag;
  private int samples;
  private int changed;
  private int traceSeen;
  private String stoppedBy;
  private JSONObject matchedLog;
  private final List<String> errors = new ArrayList<>();

  private FrameCapture(JSONObject c, File dir, Device device) throws JSONException {
    this.device = device;
    this.dir = dir;
    this.request = c;
    quietMs = Math.max(0, c.optLong("quietMs", DEFAULT_QUIET_MS));
    maxMs = Math.max(1, c.optLong("maxMs", DEFAULT_MAX_MS));
    pollMs = Math.max(1, c.optLong("pollMs", DEFAULT_POLL_MS));
    threshold = Math.max(0, c.optDouble("threshold", 0));
    tolerance = Math.max(0, c.optInt("tolerance", 0));
    maxFrames = Math.max(1, c.optInt("maxFrames", DEFAULT_MAX_FRAMES));
    contactSheet = c.optBoolean("contactSheet", true);
    columns = Math.max(1, c.optInt("columns", 6));
    thumbWidth = Math.max(16, c.optInt("thumbWidth", 180));
    semantics = c.optBoolean("semantics", true);
    Object trace = c.opt("trace");
    traceFilter =
        trace == null || Boolean.TRUE.equals(trace)
            ? "app"
            : Boolean.FALSE.equals(trace) ? null : trace.toString();
    until = new Until();
    List<JSONObject> thenActions = new ArrayList<>();
    parseUntil(c.opt("until"), until, thenActions);
    then = thenActions.iterator();
    startUptime = device.uptimeMillis();
    startWall = device.wallNanos();
    lastChangeUptime = startUptime;
    lastActionUptime = startUptime;
    startFloor = device.clockFloorMillis();
    startLag = lag(startUptime, startWall);
  }

  /**
   * Starts a capture: the screen as it is (frame 0), then the {@code start} action(s). Call {@link
   * #tick} every {@link #pollMs} until it says the capture is over, then {@link #finish}.
   */
  static FrameCapture start(JSONObject c, File dir, Device device) throws Exception {
    if (!dir.isDirectory() && !dir.mkdirs()) {
      throw new IOException("cannot create the capture directory " + dir);
    }
    FrameCapture capture = new FrameCapture(c, dir, device);
    if (capture.traceFilter != null) TraceLog.start();
    try {
      device.newLogs();
      capture.sample(true);
      capture.pending.addAll(actions(c.opt("start")));
      capture.runDue();
    } catch (RuntimeException | JSONException e) {
      if (capture.traceFilter != null) TraceLog.stop();
      capture.writer.shutdownNow();
      throw e;
    }
    return capture;
  }

  /** One sample; true once an end condition holds (or the time limit has passed). */
  boolean tick() {
    sample(false);
    long now = device.uptimeMillis();
    if (now - startUptime >= maxMs) {
      stoppedBy = "maxMs";
      return true;
    }
    // A time or a log line ends the capture whatever is still to run, before it runs.
    String ended = ended(now);
    if (ended != null) {
      stoppedBy = ended;
      return true;
    }
    runDue();
    // Idle waits for the start (or a `then` step) to play out, then runs the next `then` action.
    long at = device.uptimeMillis();
    if (!pending.isEmpty() || at < holdUntil || !idle(at)) return false;
    if (then.hasNext()) {
      pending.add(then.next());
      runDue();
      return false;
    }
    stoppedBy = "idle";
    return true;
  }

  /**
   * Runs the pending actions whose time has come: each in turn, until a {@code wait} (its {@code
   * ms}, or {@code settleMs}) or an action's {@code settleMs} holds the rest for that long on the
   * simulator's clock, while the capture goes on sampling.
   */
  private void runDue() {
    while (!pending.isEmpty() && device.uptimeMillis() >= holdUntil) {
      JSONObject action = pending.poll();
      long hold = act(action);
      // A gesture still under way (a swipe's moves, a long press's up) holds the next action too.
      long now = device.uptimeMillis();
      holdUntil = Math.max(now + hold, device.busyUntil());
    }
  }

  /** The time or log line that ends the capture now ({@code ms}, {@code log}), or null. */
  private String ended(long now) {
    for (String[] log : device.newLogs()) {
      if (matchedLog != null || !matches(log)) continue;
      {
        matchedLog =
            new Protocol.Json()
                .put("tag", log[0])
                .put("message", log[1])
                .put("sinceStartMs", now - startUptime)
                .object();
      }
    }
    if (matchedLog != null) {
      JSONObject log = matchedLog;
      matchedLog = null;
      lastLog = log;
      return "log";
    }
    if (until.ms >= 0 && now - startUptime >= until.ms) return "ms";
    return null;
  }

  /** Whether the capture is idle: nothing changed for {@code quietMs} and no UI work is due. */
  private boolean idle(long now) {
    return until.idle
        && now - lastChangeUptime >= quietMs
        && now - lastActionUptime >= quietMs
        && !device.uiBusy();
  }

  private JSONObject lastLog;

  /** Whether {@code log} ({@code {tag, message}}) is one of the lines that end the capture. */
  private boolean matches(String[] log) {
    for (Object[] want : until.logs) {
      boolean tag = want[0] == null || want[0].equals(log[0]);
      boolean message = want[1] == null || ((Pattern) want[1]).matcher(log[1]).find();
      if (tag && message) return true;
    }
    return false;
  }

  /** Runs {@code action}; answers how long it holds the next one ({@code wait}, {@code settleMs}). */
  private long act(JSONObject action) {
    String name;
    JSONObject payload;
    try {
      if (action.has("cmd")) {
        name = action.getString("cmd");
        payload = action;
      } else {
        name = action.keys().next();
        Object value = action.get(name);
        // {"tap":{"text":…}}, or a value of the command's own name: {"key":"BACK"}.
        payload =
            value instanceof JSONObject
                ? (JSONObject) value
                : JSONObject.NULL.equals(value) ? new JSONObject() : new JSONObject().put(name, value);
      }
    } catch (JSONException e) {
      throw new IllegalArgumentException("capture action " + action + ": " + e.getMessage(), e);
    }
    if (name.equals("capture")) throw new IllegalArgumentException("capture inside capture");
    long uptime = device.uptimeMillis();
    // A wait is the capture's own: it holds the next action, and the capture samples through it.
    boolean wait = name.equals("wait");
    long hold =
        wait
            ? Math.max(0, payload.optLong("ms", payload.optLong("settleMs", 0)))
            : Math.max(0, payload.optLong("settleMs", 0));
    String label = name;
    try {
      JSONObject rest = new JSONObject(payload.toString());
      rest.remove("cmd");
      rest.remove("id");
      if (rest.length() > 0) label = name + " " + rest;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    Protocol.Json entry =
        new Protocol.Json()
            .put("action", label)
            .put("uptimeMs", uptime)
            .put("sinceStartMs", uptime - startUptime)
            .put("wallMs", (device.wallNanos() - startWall) / 1_000_000)
            .put("afterFrame", changed);
    if (wait) {
      entry.put("waitMs", hold);
      actions.put(entry.object());
      return hold;
    }
    long wallBefore = device.wallNanos();
    try {
      entry.put("result", device.act(name, payload));
      // What the action itself took on each clock: an action that runs the app's work inline
      // (a tap's click handler, a navigation) takes the time that work took.
      entry
          .put("tookMs", device.uptimeMillis() - uptime)
          .put("tookWallMs", (device.wallNanos() - wallBefore) / 1_000_000);
    } catch (Exception e) {
      throw new IllegalArgumentException(
          "capture action " + label + ": " + Session.describe(e), e);
    }
    actions.put(entry.object());
    lastAction = label;
    // Only an action on the UI makes the next change one that answers input: a read does not.
    if (device.changesUi(name, payload)) inputPending = true;
    lastActionUptime = device.uptimeMillis();
    return hold;
  }

  /** Samples the screen; keeps the frame when its pixels changed (always the first). */
  private void sample(boolean first) {
    samples++;
    Shot shot;
    try {
      shot = TraceLog.muted(device::shot);
    } catch (RuntimeException e) {
      shot = null;
    }
    if (shot == null) return;
    long[] diff = first ? null : diff(last, shot, tolerance);
    if (!first) {
      long count = diff[0];
      if (count == 0 || count <= threshold * shot.pixels.length) return;
    }
    long uptime = device.uptimeMillis();
    long wall = device.wallNanos();
    last = shot;
    lastChangeUptime = uptime;
    int index = changed++;
    Protocol.Json frame = new Protocol.Json().put("index", index);
    boolean keep = index < maxFrames;
    String file = String.format(Locale.ROOT, "frame-%03d.png", index);
    if (keep) frame.put("file", file);
    frame
        .put("uptimeMs", uptime)
        .put("sinceStartMs", uptime - startUptime)
        .put("wallMs", (wall - startWall) / 1_000_000)
        .put("wallTime", Instant.ofEpochMilli(device.wallEpochMillis()).toString())
        .put("clockLagMs", lag(uptime, wall));
    if (diff != null) {
      frame
          .put("changedPixels", diff[0])
          .put(
              "changedFraction",
              Math.round(diff[0] * 10_000.0 / shot.pixels.length) / 10_000.0)
          .put(
              "region",
              new JSONArray().put(diff[1]).put(diff[2]).put(diff[3] + 1).put(diff[4] + 1));
    }
    frame.put("after", lastAction == null ? (first ? "start" : null) : lastAction);
    boolean afterInput = inputPending;
    frame.put("afterInput", afterInput);
    int frameSwaps = 0;
    if (semantics) {
      List<RedrawReport.UiNode> nodes;
      try {
        nodes = TraceLog.muted(device::nodes);
      } catch (RuntimeException e) {
        nodes = lastNodes;
        error("semantics: " + e);
      }
      if (!first) {
        JSONObject redraw = RedrawReport.diff(lastNodes, nodes, afterInput);
        frame.put("redraw", redraw);
        JSONArray s = redraw.optJSONArray("swaps");
        for (int i = 0; s != null && i < s.length(); i++) {
          JSONObject swap = s.optJSONObject(i);
          try {
            swap.put("frame", index);
            swap.put("sinceStartMs", uptime - startUptime);
          } catch (JSONException e) {
            throw new IllegalStateException(e);
          }
          swaps.put(swap);
          frameSwaps++;
        }
        // Input is answered by the first frame whose semantics changed, not by a ripple.
        if (!RedrawReport.same(lastNodes, nodes)) inputPending = false;
      }
      lastNodes = nodes;
    } else if (!first) {
      inputPending = false;
    }
    JSONArray trace = traceSince();
    if (trace.length() > 0) frame.put("trace", trace);
    JSONObject json = frame.object();
    frames.put(json);
    if (!keep) return;
    BufferedImage image = image(shot);
    Map<String, String> text =
        Map.of(
            "Title", "android-simulator capture frame " + index,
            "capture:frame", json.toString());
    File target = new File(dir, file);
    writes.add(
        writer.submit(
            () -> {
              writePng(image, target, text);
              return null;
            }));
    if (contactSheet) {
      Color border =
          frameSwaps > 0
              ? new Color(0xE5, 0x39, 0x35)
              : afterInput && !first ? new Color(0x1E, 0x88, 0xE5) : null;
      cells.add(
          new ContactSheet.Cell(
              ContactSheet.thumbnail(image, thumbWidth),
              "#" + index + " +" + (uptime - startUptime) + "ms",
              border));
    }
  }

  /** The app's trace sections that began since the last frame, by name, filtered. */
  private JSONArray traceSince() {
    JSONArray names = new JSONArray();
    if (traceFilter == null) return names;
    List<TraceLog.Section> all = TraceLog.snapshot();
    java.util.Set<String> seen = new java.util.LinkedHashSet<>();
    for (int i = traceSeen; i < all.size(); i++) {
      if (keepTrace(all.get(i).name)) seen.add(all.get(i).name);
    }
    traceSeen = all.size();
    for (String name : seen) names.put(name);
    return names;
  }

  private boolean keepTrace(String name) {
    if (traceFilter == null) return false;
    if (traceFilter.equals("all")) return true;
    if (traceFilter.equals("app")) {
      for (String prefix : FRAMEWORK_TRACE) if (name.startsWith(prefix)) return false;
      return true;
    }
    return name.startsWith(traceFilter);
  }

  /**
   * Ends the capture: waits for the frames to be written, writes the contact sheet and {@code
   * capture.json}, and answers the summary.
   */
  JSONObject finish() throws Exception {
    long uptime = device.uptimeMillis();
    long wall = device.wallNanos();
    List<TraceLog.Section> sections = traceFilter == null ? List.of() : TraceLog.stop();
    int traceDropped = traceFilter == null ? 0 : TraceLog.dropped();
    writer.shutdown();
    for (java.util.concurrent.Future<?> f : writes) {
      try {
        f.get(30, TimeUnit.SECONDS);
      } catch (Exception e) {
        error("writing a frame: " + e);
      }
    }
    writer.awaitTermination(5, TimeUnit.SECONDS);
    String sheet = null;
    if (contactSheet && !cells.isEmpty()) {
      try {
        ImageIO.write(
            ContactSheet.render(cells, columns), "png", new File(dir, "contact-sheet.png"));
        sheet = new File(dir, "contact-sheet.png").getPath();
      } catch (Exception e) {
        error("contact sheet: " + e);
      }
    }
    long uptimeMs = uptime - startUptime;
    long wallMs = (wall - startWall) / 1_000_000;
    // Drift is how far the simulator's clock ran ahead of real time over the capture (the floor
    // falls), as against standing still through a turn at the start or the end (the lags).
    long driftMs = startFloor - device.clockFloorMillis();
    long endLag = lag(uptime, wall);
    Protocol.Json summary =
        new Protocol.Json()
            .put("schema", SCHEMA)
            .put("dir", dir.getPath())
            .put("start", request.opt("start") == null ? "now" : request.opt("start"))
            .put("until", request.opt("until") == null ? "idle" : request.opt("until"))
            .put("stoppedBy", stoppedBy)
            .put("frames", changed)
            .put("framesWritten", Math.min(changed, maxFrames))
            .put("samples", samples)
            .put("swaps", swaps)
            .put("actions", actions)
            .put(
                "clock",
                new Protocol.Json()
                    .put("uptimeMs", uptimeMs)
                    .put("wallMs", wallMs)
                    .put("driftMs", driftMs)
                    .put("lagStartMs", startLag)
                    .put("lagEndMs", endLag)
                    .put(
                        "ratio",
                        wallMs <= 0 ? null : Math.round((wallMs + driftMs) * 100.0 / wallMs) / 100.0)
                    .put("startUptimeMs", startUptime)
                    .object());
    if (lastLog != null) summary.put("log", lastLog);
    if (sheet != null) summary.put("contactSheet", sheet);
    JSONArray trace = new JSONArray();
    for (TraceLog.Section s : sections) {
      if (!keepTrace(s.name)) continue;
      Protocol.Json t =
          new Protocol.Json()
              .put("name", s.name)
              .put("thread", s.thread)
              .put("beginMs", s.beginUptimeMs - startUptime)
              .put("beginWallMs", (s.beginWallNanos - startWall) / 1_000_000)
              .put("beginFrame", frameAt(s.beginUptimeMs));
      if (s.async) t.put("async", true);
      if (s.endUptimeMs >= 0) {
        t.put("endMs", s.endUptimeMs - startUptime)
            .put("endWallMs", (s.endWallNanos - startWall) / 1_000_000)
            .put("endFrame", frameAt(s.endUptimeMs));
      }
      trace.put(t.object());
    }
    if (traceFilter != null) summary.put("trace", trace);
    if (traceDropped > 0) summary.put("traceDropped", traceDropped);
    if (!errors.isEmpty()) summary.put("errors", new JSONArray(errors));
    JSONObject full = new JSONObject(summary.object().toString());
    full.put("frameList", frames);
    Files.writeString(
        new File(dir, "capture.json").toPath(), full.toString(2), StandardCharsets.UTF_8);
    // The answer: each frame without its node lists (capture.json has them).
    JSONArray brief = new JSONArray();
    for (int i = 0; i < frames.length(); i++) {
      JSONObject f = new JSONObject(frames.getJSONObject(i).toString());
      JSONObject redraw = (JSONObject) f.remove("redraw");
      if (redraw != null) {
        f.put("added", redraw.getJSONArray("added").length());
        f.put("removed", redraw.getJSONArray("removed").length());
        f.put("changed", redraw.getJSONArray("changed").length());
        if (redraw.getJSONArray("moved").length() > 0) f.put("moved", redraw.get("moved"));
        f.put("swaps", redraw.getJSONArray("swaps").length());
        if (redraw.optBoolean("screenChanged")) f.put("screenChanged", true);
      }
      brief.put(f);
    }
    JSONObject answer = summary.object();
    answer.put("path", new File(dir, "capture.json").getPath());
    answer.put("frameList", brief);
    return answer;
  }

  /** How far the simulator's clock stands behind real time now: through a turn, it stands still. */
  private long lag(long uptime, long wallNanos) {
    return Math.max(0, wallNanos / 1_000_000 - uptime - device.clockFloorMillis());
  }

  /** The index of the last frame kept at or before {@code uptime}, or -1 before the first. */
  private int frameAt(long uptime) {
    int at = -1;
    for (int i = 0; i < frames.length(); i++) {
      if (frames.optJSONObject(i).optLong("uptimeMs") <= uptime) at = i;
    }
    return at;
  }

  private void error(String message) {
    if (errors.size() < 20) errors.add(message);
  }

  /**
   * How {@code b} differs from {@code a}: {@code {pixels changed, left, top, right, bottom}} of the
   * changed region (inclusive), a pixel changed when a channel differs by more than {@code
   * tolerance}. A different size changes every pixel.
   */
  static long[] diff(Shot a, Shot b, int tolerance) {
    if (a == null || a.width != b.width || a.height != b.height) {
      return new long[] {b.pixels.length, 0, 0, b.width - 1, b.height - 1};
    }
    long count = 0;
    int left = Integer.MAX_VALUE;
    int top = Integer.MAX_VALUE;
    int right = -1;
    int bottom = -1;
    int[] p = a.pixels;
    int[] q = b.pixels;
    for (int y = 0, i = 0; y < b.height; y++) {
      for (int x = 0; x < b.width; x++, i++) {
        int u = p[i];
        int v = q[i];
        if (u == v) continue;
        if (tolerance > 0
            && Math.abs(((u >> 24) & 0xFF) - ((v >> 24) & 0xFF)) <= tolerance
            && Math.abs(((u >> 16) & 0xFF) - ((v >> 16) & 0xFF)) <= tolerance
            && Math.abs(((u >> 8) & 0xFF) - ((v >> 8) & 0xFF)) <= tolerance
            && Math.abs((u & 0xFF) - (v & 0xFF)) <= tolerance) {
          continue;
        }
        count++;
        if (x < left) left = x;
        if (x > right) right = x;
        if (y < top) top = y;
        if (y > bottom) bottom = y;
      }
    }
    return count == 0 ? new long[] {0, 0, 0, -1, -1} : new long[] {count, left, top, right, bottom};
  }

  private static BufferedImage image(Shot shot) {
    BufferedImage image =
        new BufferedImage(shot.width, shot.height, BufferedImage.TYPE_INT_ARGB);
    image.setRGB(0, 0, shot.width, shot.height, shot.pixels, 0, shot.width);
    return image;
  }

  /** A PNG with {@code text} as its {@code tEXt} chunks. */
  static void writePng(BufferedImage image, File file, Map<String, String> text)
      throws IOException {
    ImageWriter writer = ImageIO.getImageWritersByFormatName("png").next();
    try (ImageOutputStream out = ImageIO.createImageOutputStream(file)) {
      writer.setOutput(out);
      IIOMetadata metadata =
          writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image), null);
      IIOMetadataNode chunks = new IIOMetadataNode("tEXt");
      for (Map.Entry<String, String> e : text.entrySet()) {
        IIOMetadataNode entry = new IIOMetadataNode("tEXtEntry");
        entry.setAttribute("keyword", e.getKey());
        entry.setAttribute("value", e.getValue());
        chunks.appendChild(entry);
      }
      IIOMetadataNode root = new IIOMetadataNode("javax_imageio_png_1.0");
      root.appendChild(chunks);
      metadata.mergeTree("javax_imageio_png_1.0", root);
      writer.write(null, new IIOImage(image, null, metadata), null);
    } finally {
      writer.dispose();
    }
  }

  /** The actions in {@code start}: none for {@code "now"} or nothing. */
  static List<JSONObject> actions(Object start) throws JSONException {
    List<JSONObject> out = new ArrayList<>();
    if (start == null || JSONObject.NULL.equals(start) || "now".equals(start)) return out;
    if (start instanceof JSONArray) {
      JSONArray array = (JSONArray) start;
      for (int i = 0; i < array.length(); i++) out.addAll(actions(array.get(i)));
      return out;
    }
    if (start instanceof String) {
      out.add(new JSONObject().put("cmd", start));
      return out;
    }
    if (start instanceof JSONObject) {
      JSONObject o = (JSONObject) start;
      if (!o.has("cmd") && o.length() != 1) {
        throw new IllegalArgumentException(
            "a capture action is {\"<cmd>\":{…}} or {\"cmd\":\"<cmd>\",…}, not " + o);
      }
      out.add(o);
      return out;
    }
    throw new IllegalArgumentException("a capture action is a command object, not " + start);
  }

  /** Reads {@code until}: "idle", {"idle"…, "ms"…, "log"…, "then"…}, or an array (any of them). */
  private static void parseUntil(Object value, Until into, List<JSONObject> then)
      throws JSONException {
    if (value == null || JSONObject.NULL.equals(value) || "idle".equals(value)) {
      into.idle = true;
      return;
    }
    if (value instanceof Number) {
      long ms = ((Number) value).longValue();
      into.ms = into.ms < 0 ? ms : Math.min(into.ms, ms);
      return;
    }
    if (value instanceof JSONArray) {
      JSONArray array = (JSONArray) value;
      for (int i = 0; i < array.length(); i++) parseUntil(array.get(i), into, then);
      return;
    }
    if (!(value instanceof JSONObject)) {
      throw new IllegalArgumentException(
          "until is \"idle\", {\"ms\":…}, {\"log\":{\"tag\":…,\"message\":…}}, {\"then\":[…]}"
              + " or an array of them, not "
              + value);
    }
    JSONObject o = (JSONObject) value;
    boolean any = false;
    if (o.has("idle")) {
      into.idle = o.optBoolean("idle", true);
      any = true;
    }
    if (o.has("ms")) {
      // Whichever comes first: the earliest of several times.
      long ms = o.getLong("ms");
      into.ms = into.ms < 0 ? ms : Math.min(into.ms, ms);
      any = true;
    }
    if (o.has("log")) {
      Object log = o.get("log");
      if (log instanceof String) {
        into.logs.add(new Object[] {null, Pattern.compile(Pattern.quote((String) log))});
      } else {
        JSONObject l = (JSONObject) log;
        Pattern message =
            l.has("regex")
                ? Pattern.compile(l.getString("regex"))
                : l.has("message") ? Pattern.compile(Pattern.quote(l.getString("message"))) : null;
        into.logs.add(new Object[] {l.has("tag") ? l.getString("tag") : null, message});
      }
      any = true;
    }
    if (o.has("then")) {
      then.addAll(actions(o.get("then")));
      // The actions run each time the capture is idle; the last one ends at idle too. A time or a
      // log line beside them still ends the capture first.
      into.idle = true;
      any = true;
    }
    if (!any) throw new IllegalArgumentException("until has none of idle, ms, log or then: " + o);
  }
}
