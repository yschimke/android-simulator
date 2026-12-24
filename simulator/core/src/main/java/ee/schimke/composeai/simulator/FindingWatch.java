package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.WindowInsets;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Runs the {@link Findings} rules against the running app: the screen ({@link FindingScan}) once it
 * has been left alone for a moment, the main thread ({@link MainThreadWatch}), the session's events
 * (errors, ignored permission requests), uncaught exceptions, each resumed activity's back
 * handling, and Compose's recomposer. Everything here is skipped while no rule needing it is on.
 */
final class FindingWatch {

  /** A screen is judged once nothing has been sent to it for this long. */
  static final long QUIET_MS = 500;

  /** And at most this often. */
  static final long SCAN_EVERY_MS = 1_000;

  /** Recompositions a second that, held for {@link #LOOP_WINDOW_MS}, count as a loop. */
  static final long LOOP_PER_SECOND = 20;

  static final long LOOP_WINDOW_MS = 5_000;

  private final Application app;
  private final Navigator navigator;
  private final Findings findings;
  private final Supplier<Bitmap> screenshot;
  private MainThreadWatch main;
  private java.util.function.Consumer<org.json.JSONObject> onAnr = anr -> {};

  private volatile long lastInput = now();
  private long lastScan;
  private int lastSignature;

  private long recomposerSampleAt;
  private long lastChangeCount = -1;
  private long loopSince = -1;
  private long loopStartCount;
  private int loopStartPixels;
  private boolean recomposerMissing;

  private FindingWatch(
      Application app, Navigator navigator, Findings findings, Supplier<Bitmap> screenshot) {
    this.app = app;
    this.navigator = navigator;
    this.findings = findings;
    this.screenshot = screenshot;
  }

  static FindingWatch create(
      Application app, Navigator navigator, Protocol protocol, Supplier<Bitmap> screenshot) {
    Findings findings = Findings.install(protocol::event);
    FindingWatch watch = new FindingWatch(app, navigator, findings, screenshot);
    findings.context(watch::topActivity);
    protocol.addListener(watch::onEvent);
    watch.onAnr = anr -> protocol.event("error", anr);
    watch.catchUncaught();
    app.registerActivityLifecycleCallbacks(watch.new Resumes());
    return watch;
  }

  Findings findings() {
    return findings;
  }

  private static long now() {
    return System.nanoTime() / 1_000_000;
  }

  /** The class of the app's top activity, or null. */
  private String topActivity() {
    Navigator.Entry top = navigator.top();
    if (top == null || !top.isApps()) return null;
    Activity activity = top.controller.get();
    return activity == null ? null : activity.getClass().getName();
  }

  // ---------------------------------------------------------------------------------------------
  // The main loop

  /** At the start of each loop turn, before the session's own work. */
  void turnStarted() {
    if (main == null) {
      String packageName = app.getPackageName();
      main =
          new MainThreadWatch(
              Thread.currentThread(),
              packageName,
              MainThreadWatch.anrMs(),
              anr -> {
                org.json.JSONObject event = anr.toJson(packageName);
                String message = event.optString("message");
                // As a device's log has it, with the stack a person reads first.
                StringBuilder log = new StringBuilder("simulator: ").append(message);
                for (StackTraceElement frame : anr.stack) log.append("\n    at ").append(frame);
                System.err.println(log);
                ee.schimke.composeai.simulator.errors.ErrorReport.app("anr", message);
                onAnr.accept(event);
              });
      main.start();
    }
    main.turned();
  }


  /** At the end of each loop turn, when the app's messages run next. */
  void turnEnded() {
    if (findings.any()) {
      try {
        if (findings.anySnapshot()) maybeScan();
        if (findings.on("compose.recomposition-loop")) recomposition();
      } catch (Throwable t) {
        // A rule that fails must not take the session with it.
        System.err.println("simulator: findings scan failed: " + t);
      }
    }
  }

  /** A command that may change what is on screen: hold the next scan until it has settled. */
  void input() {
    lastInput = now();
  }

  /** What a command answered, for the findings only its answer shows. */
  void answered(String name, JSONObject result) {
    if (result == null || !"kill".equals(name)) return;
    String error = Protocol.string(result, "error");
    if (error == null) return;
    findings.add(
        "state.unparcelable",
        error,
        "the app's saved state would be lost on process death: " + error,
        "high",
        new Protocol.Json().put("error", error).object());
  }

  /**
   * The {@code findings} command: {@link Findings#command}, after {@code scan} (judge the screen
   * now, as it is).
   */
  JSONObject command(JSONObject c) throws JSONException {
    JSONObject result = findings.command(c);
    // What was found is forgotten: the screen as it is must be judged again to report it again.
    if (c.optBoolean("clear", false)) lastSignature = 0;
    if (!c.optBoolean("scan", false) || !findings.anySnapshot()) return result;
    // Asked for: judge this screen even if it looks like the last one judged.
    lastSignature = 0;
    scan();
    JSONObject again = new JSONObject();
    if (c.has("since")) again.put("since", c.get("since"));
    if (c.optBoolean("rules", false)) again.put("rules", true);
    return findings.command(again);
  }

  private void maybeScan() {
    long now = now();
    if (now - lastInput < QUIET_MS || now - lastScan < SCAN_EVERY_MS) return;
    lastScan = now;
    scan();
  }

  /** Judges the top activity's window as it is now. */
  void scan() {
    Navigator.Entry top = navigator.top();
    if (top == null || !top.isApps()) return;
    Activity activity = top.controller.get();
    if (activity == null || activity.getWindow() == null) return;
    View decor = activity.getWindow().getDecorView();
    if (decor == null || !decor.isShown()) return;
    // The activity's window and its dialogs and popups, top-most last.
    List<FindingScan.Node> windows = new ArrayList<>();
    Hierarchy hierarchy = new Hierarchy();
    for (Hierarchy.Node root : hierarchy.windowsOf(decor)) windows.add(convert(root));
    if (windows.isEmpty()) return;
    DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    FindingScan.Screen screen =
        new FindingScan.Screen(metrics.widthPixels, metrics.heightPixels, metrics.density);
    screen.round = FormFactor.isRound();
    insets(decor, screen);
    // A dialog or popup reaches into the cutout by its own mode, not the activity's.
    for (int i = 0; i < hierarchy.windowRoots.size(); i++) {
      View root = hierarchy.windowRoots.get(i);
      if (root == decor) continue;
      List<int[]> own = cutoutsOf(root, screen);
      if (own != null) screen.windowCutouts.put(i, own);
    }
    FindingScan.Pixels pixels = null;
    Bitmap shot = null;
    if (findings.on("a11y.contrast") || (screen.round && findings.on("wear.round-clip"))) {
      shot = capture();
      if (shot != null && shot.getWidth() == screen.width && shot.getHeight() == screen.height) {
        Bitmap bitmap = shot;
        pixels = n -> under(bitmap, n);
      }
    }
    // The same screen, judged by the same rules, as last time: every hit is already reported. The
    // pixels count when a rule reads them (a colour can change with the tree as it was).
    int signature =
        java.util.Objects.hash(
            signature(windows),
            findings.enabledIds(),
            screen.width,
            screen.height,
            screen.round,
            screen.statusBar,
            screen.navigationBar,
            screen.ime,
            cutoutsHash(screen),
            pixels == null ? 0 : pixelHash(shot));
    if (signature == lastSignature) {
      if (shot != null) shot.recycle();
      return;
    }
    lastSignature = signature;
    try {
      for (FindingScan.Hit hit : FindingScan.scan(windows, screen, findings::on, pixels)) {
        findings.add(hit.id, hit.subject, hit.summary, hit.confidence, hit.evidence);
      }
    } finally {
      if (shot != null) shot.recycle();
    }
  }

  private static int cutoutsHash(FindingScan.Screen screen) {
    int hash = 1;
    for (int[] c : screen.cutouts) hash = 31 * hash + java.util.Arrays.hashCode(c);
    for (java.util.Map.Entry<Integer, List<int[]>> e :
        new java.util.TreeMap<>(screen.windowCutouts).entrySet()) {
      hash = 31 * hash + e.getKey();
      for (int[] c : e.getValue()) hash = 31 * hash + java.util.Arrays.hashCode(c);
    }
    return hash;
  }

  private Bitmap capture() {
    try {
      return SystemWork.run(screenshot::get);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static int[] under(Bitmap bitmap, FindingScan.Node n) {
    int left = Math.max(0, n.left);
    int top = Math.max(0, n.top);
    int right = Math.min(bitmap.getWidth(), n.right);
    int bottom = Math.min(bitmap.getHeight(), n.bottom);
    if (right <= left || bottom <= top) return null;
    int w = right - left;
    int h = bottom - top;
    int[] pixels = new int[w * h];
    bitmap.getPixels(pixels, 0, w, left, top, w, h);
    return pixels;
  }

  private static void insets(View decor, FindingScan.Screen screen) {
    if (Build.VERSION.SDK_INT < 30) return;
    WindowInsets insets = decor.getRootWindowInsets();
    if (insets == null) return;
    screen.statusBar = insets.getInsets(WindowInsets.Type.statusBars()).top;
    screen.navigationBar = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
    screen.ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
    cutouts(decor, insets, screen);
  }

  /**
   * The cutout's rects, on screen, where the window reaches into them as it would on a device,
   * which moves a window clear of the rest (the simulator does not move its frame): see {@link
   * #cutoutReach}.
   */
  private static void cutouts(View decor, WindowInsets insets, FindingScan.Screen screen) {
    List<int[]> rects = cutoutsOf(decor, insets, screen);
    if (rects != null) screen.cutouts.addAll(rects);
  }

  /** The cutout rects window [root] reaches into, or null where its insets are not known. */
  static List<int[]> cutoutsOf(View root, FindingScan.Screen screen) {
    if (Build.VERSION.SDK_INT < 30) return null;
    WindowInsets insets = root.getRootWindowInsets();
    return insets == null ? null : cutoutsOf(root, insets, screen);
  }

  private static List<int[]> cutoutsOf(
      View decor, WindowInsets insets, FindingScan.Screen screen) {
    List<int[]> rects = new ArrayList<>();
    android.view.DisplayCutout cutout = insets.getDisplayCutout();
    if (cutout == null) return rects;
    int reach = REACH_ALL;
    if (decor.getLayoutParams() instanceof android.view.WindowManager.LayoutParams params) {
      reach =
          cutoutReach(params.layoutInDisplayCutoutMode, edgeToEdgeEnforced(decor), floating(decor));
    }
    if (reach == REACH_NONE) return rects;
    int height = decor.getHeight();
    int[] xy = new int[2];
    decor.getLocationOnScreen(xy);
    for (android.graphics.Rect r : cutout.getBoundingRects()) {
      if (r.isEmpty()) continue;
      if (reach == REACH_BARS && !inABar(r, height, screen.statusBar, screen.navigationBar)) {
        continue;
      }
      rects.add(new int[] {r.left + xy[0], r.top + xy[1], r.right + xy[0], r.bottom + xy[1]});
    }
    return rects;
  }

  static final int REACH_NONE = 0;
  static final int REACH_BARS = 1;
  static final int REACH_ALL = 2;

  /**
   * How much of the cutout a window with {@code layoutInDisplayCutoutMode} [mode] reaches into on a
   * device. With edge to edge enforced (API 35 on, for an app targeting it) a window that is not
   * floating is laid out as {@code ALWAYS}: all of it. A floating one (a dialog, {@code
   * windowIsFloating}) keeps its own mode, as {@code PhoneWindow} leaves it. {@code ALWAYS} and
   * {@code SHORT_EDGES} reach all of it; {@code NEVER} none. {@code DEFAULT} reaches only a cutout
   * inside the status or navigation bar, where a full-screen window is laid out (a side cutout in
   * landscape or a waterfall edge is kept clear of), and none for a floating window, which is laid
   * out clear of the bars and so of the cutout.
   */
  static int cutoutReach(int mode, boolean edgeToEdgeEnforced, boolean floating) {
    if (edgeToEdgeEnforced && !floating) return REACH_ALL;
    switch (mode) {
      case android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER:
        return REACH_NONE;
      case android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT:
        return floating ? REACH_NONE : REACH_BARS;
      default:
        return REACH_ALL;
    }
  }

  /** Whether [decor]'s window is floating ({@code windowIsFloating}), as a dialog's is. */
  private static boolean floating(View decor) {
    android.util.TypedValue value = new android.util.TypedValue();
    return decor.getContext().getTheme().resolveAttribute(android.R.attr.windowIsFloating, value, true)
        && value.type == android.util.TypedValue.TYPE_INT_BOOLEAN
        && value.data != 0;
  }

  /**
   * Whether [r], in the window's coordinates, lies within the status bar along the top or the
   * navigation bar along the bottom of a window [height] tall: where a {@code DEFAULT} window is
   * laid out into a cutout.
   */
  static boolean inABar(android.graphics.Rect r, int height, int statusBar, int navigationBar) {
    if (r.top <= 0 && r.bottom <= statusBar) return true;
    return navigationBar > 0 && r.bottom >= height && r.top >= height - navigationBar;
  }

  /** Android 15's edge to edge: API 35 or later, for an app that targets it. */
  private static boolean edgeToEdgeEnforced(View decor) {
    return Build.VERSION.SDK_INT >= 35
        && decor.getContext().getApplicationInfo().targetSdkVersion >= 35;
  }

  static FindingScan.Node convert(Hierarchy.Node from) {
    FindingScan.Node node =
        new FindingScan.Node(
            from.cls, from.bounds.left, from.bounds.top, from.bounds.right, from.bounds.bottom);
    node.text = from.text;
    node.desc = from.desc;
    node.id = from.id;
    node.flags.addAll(from.flags);
    node.textSize(from.textSizePx, from.bold);
    if (from.textBounds != null) {
      node.textBox(
          from.textBounds.left, from.textBounds.top, from.textBounds.right, from.textBounds.bottom);
    }
    for (Hierarchy.Node child : from.children) node.add(convert(child));
    return node;
  }

  private static int signature(List<FindingScan.Node> windows) {
    int hash = 1;
    for (FindingScan.Node window : windows) hash = hash * 31 + signature(window);
    return hash;
  }

  private static int signature(FindingScan.Node node) {
    int hash =
        java.util.Objects.hash(
            node.cls,
            node.text,
            node.desc,
            node.left,
            node.top,
            node.right,
            node.bottom,
            node.flags);
    for (FindingScan.Node child : node.children) hash = hash * 31 + signature(child);
    return hash;
  }

  // ---------------------------------------------------------------------------------------------
  // Compose

  /**
   * Samples Compose's recomposition count once a second. Recomposing more than {@link
   * #LOOP_PER_SECOND} times a second for {@link #LOOP_WINDOW_MS} with no input, while the screen's
   * pixels do not change, is a loop: work that shows nothing.
   */
  private void recomposition() {
    long now = now();
    if (now - recomposerSampleAt < 1_000) return;
    recomposerSampleAt = now;
    long count = changeCount();
    if (count < 0) return;
    long previous = lastChangeCount;
    lastChangeCount = count;
    if (previous < 0) return;
    boolean busy = count - previous >= LOOP_PER_SECOND && now - lastInput >= QUIET_MS;
    if (!busy) {
      loopSince = -1;
      return;
    }
    if (loopSince < 0 || lastInput > loopSince) {
      loopSince = now;
      loopStartCount = previous;
      loopStartPixels = pixelHash();
      return;
    }
    if (now - loopSince < LOOP_WINDOW_MS) return;
    int pixels = pixelHash();
    long recompositions = count - loopStartCount;
    long seconds = Math.max(1, (now - loopSince) / 1000);
    boolean still = pixels != 0 && pixels == loopStartPixels;
    loopSince = -1;
    if (!still) return;
    String activity = topActivity();
    findings.add(
        "compose.recomposition-loop",
        String.valueOf(activity),
        String.format(
            java.util.Locale.ROOT,
            "Compose recomposed about %d times a second for %d s while the screen did not change",
            recompositions / seconds,
            seconds),
        "medium",
        new Protocol.Json().put("recompositions", recompositions).put("seconds", seconds).object());
  }

  private int pixelHash() {
    Bitmap shot = capture();
    if (shot == null) return 0;
    try {
      return pixelHash(shot);
    } finally {
      shot.recycle();
    }
  }

  private static int pixelHash(Bitmap shot) {
    int[] pixels = new int[shot.getWidth() * shot.getHeight()];
    shot.getPixels(pixels, 0, shot.getWidth(), 0, 0, shot.getWidth(), shot.getHeight());
    int hash = java.util.Arrays.hashCode(pixels);
    return hash == 0 ? 1 : hash;
  }

  /** The total of every running Recomposer's change count, or -1 without Compose. */
  private long changeCount() {
    if (recomposerMissing) return -1;
    try {
      ClassLoader loader = app.getClassLoader();
      Class<?> recomposer = Class.forName("androidx.compose.runtime.Recomposer", false, loader);
      Object companion = recomposer.getField("Companion").get(null);
      Object flow = companion.getClass().getMethod("getRunningRecomposers").invoke(companion);
      Method value =
          Class.forName("kotlinx.coroutines.flow.StateFlow", false, loader).getMethod("getValue");
      Method changes =
          Class.forName("androidx.compose.runtime.RecomposerInfo", false, loader)
              .getMethod("getChangeCount");
      long total = 0;
      for (Object info : (Iterable<?>) value.invoke(flow)) total += (Long) changes.invoke(info);
      return total;
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      recomposerMissing = true;
      return -1;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Events, exceptions, activities

  private void onEvent(JSONObject line) {
    String event = line.optString("event");
    if (event.equals("error")) {
      error(line);
    } else if (event.equals("permissions") && "answered".equals(line.optString("state"))) {
      JSONArray results = line.optJSONArray("results");
      if (results == null) return;
      for (int i = 0; i < results.length(); i++) {
        JSONObject r = results.optJSONObject(i);
        if (r == null || !"ignored".equals(r.optString("by"))) continue;
        String permission = r.optString("permission");
        String reason = Protocol.string(r, "reason");
        findings.add(
            "perm.ignored",
            permission,
            "the request for "
                + permission
                + " is ignored by the platform"
                + (reason == null ? "" : ": " + reason),
            "high",
            r);
      }
    }
  }

  private void error(JSONObject line) {
    String kind = line.optString("kind", "error");
    String message = line.optString("message", String.valueOf(line));
    if (kind.equals("foregroundService")) {
      findings.add(
          "app.fgs-not-started", line.optString("service", message), message, "high", line);
      return;
    }
    String subject = kind + ": " + (message.length() > 200 ? message.substring(0, 200) : message);
    findings.add("app.error", subject, kind + ": " + message, "high", line);
  }

  private void catchUncaught() {
    Thread.UncaughtExceptionHandler next = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, error) -> {
          try {
            StackTraceElement frame = null;
            List<String> prefixes = MainThreadWatch.appPrefixes(app.getPackageName());
            for (Throwable t = error; t != null && frame == null; t = t.getCause()) {
              for (StackTraceElement e : t.getStackTrace()) {
                if (MainThreadWatch.isApp(e.getClassName(), prefixes)) {
                  frame = e;
                  break;
                }
              }
            }
            String where = frame != null ? frame.toString() : "thread " + thread.getName();
            findings.add(
                "crash.uncaught",
                error.getClass().getName() + "@" + where,
                error + " (in " + where + ")",
                "high",
                new Protocol.Json()
                    .put("thread", thread.getName())
                    .put("exception", String.valueOf(error))
                    .put("stack", MainThreadWatch.frames(error.getStackTrace(), 30))
                    .object());
          } catch (RuntimeException e) {
            System.err.println("simulator: could not report a crash finding: " + e);
          }
          if (next != null) next.uncaughtException(thread, error);
        });
  }

  /** Whether [activity] has the callback API, and with it predictive back. */
  static Boolean predictiveBack(Context activity) {
    if (Build.VERSION.SDK_INT < 33) return null;
    try {
      Class<?> dispatcher = Class.forName("android.window.WindowOnBackInvokedDispatcher");
      Method enabled =
          dispatcher.getDeclaredMethod("isOnBackInvokedCallbackEnabled", Context.class);
      enabled.setAccessible(true);
      return (Boolean) enabled.invoke(null, activity);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  private final class Resumes implements Application.ActivityLifecycleCallbacks {
    @Override
    public void onActivityResumed(Activity activity) {
      if (!findings.on("back.predictive-disabled")) return;
      String name = activity.getClass().getName();
      if (name.startsWith("ee.schimke.composeai.simulator.")) return;
      Boolean enabled = predictiveBack(activity);
      if (enabled == null || enabled) return;
      findings.add(
          "back.predictive-disabled",
          name,
          name
              + " has not opted in to predictive back: Back arrives as KEYCODE_BACK and shows no"
              + " back preview",
          "high",
          new Protocol.Json()
              .put("activity", name)
              .put("targetSdk", activity.getApplicationInfo().targetSdkVersion)
              .object());
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle state) {}

    @Override
    public void onActivityStarted(Activity activity) {}

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivityStopped(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}
  }

  void stop() {
    if (main != null) main.stop();
  }
}
