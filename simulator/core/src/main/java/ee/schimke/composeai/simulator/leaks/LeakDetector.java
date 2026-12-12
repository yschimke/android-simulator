package ee.schimke.composeai.simulator.leaks;

import android.app.Application;
import android.util.Log;
import ee.schimke.composeai.simulator.Protocol;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowDebug;
import java.io.File;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Finds the app's leaked activities as LeakCanary does, without LeakCanary in the APK: it watches
 * each activity the app destroys, and one still reachable {@value #RETAINED_AFTER_MS} ms later,
 * after a garbage collection, is retained. Analysing dumps the simulator JVM's heap and runs Shark,
 * LeakCanary's analyzer, over it, for the shortest strong path from a GC root to each retained
 * object: the leak trace, in LeakCanary's format.
 *
 * <p>Watching costs a weak reference per destroyed activity, so it is always on. Everything else
 * is asked for: the {@code leaks} command ({@code op} {@code status}, the default, collects
 * garbage and says what is retained; {@code analyze} dumps and analyses; {@code clear} forgets), or
 * {@code --detect-leaks}, which checks each watched object when it is due and analyses once
 * objects are retained, writing the leaks to logcat under {@value #TAG}.
 *
 * <p>Shark comes from the distribution's {@code lib-leaks/}, in a class loader of its own: an app
 * that bundles LeakCanary carries its own Shark, which the sandbox serves before the runtime's.
 */
public final class LeakDetector {

  /** {@code --detect-leaks}: check and analyse without being asked. */
  public static final String AUTO_PROPERTY = "composeai.simulator.detectLeaks";

  /** Where {@code lib-leaks/} is, when not beside the class path's {@code lib-simulator/}. */
  public static final String DIR_PROPERTY = "composeai.cli.libLeaksDir";

  static final String TAG = "LeakDetector";

  /** LeakCanary's {@code watchDurationMillis}: how long a destroyed object may take to go. */
  static final long RETAINED_AFTER_MS = 5_000;

  /** {@link #RETAINED_AFTER_MS}, but for tests. */
  static volatile long retainedAfterMs = RETAINED_AFTER_MS;

  /** With {@code --detect-leaks}, how long to wait for more objects before analysing. */
  static final long ANALYZE_AFTER_MS = 2_000;

  /** The most objects watched at once; the oldest go first. */
  static final int MAX_WATCHED = 2_000;

  static final String ANALYSIS_CLASS = "ee.schimke.composeai.leaks.LeakAnalysis";

  private static final List<WatchedReference> watched = new ArrayList<>();
  private static final ReferenceQueue<Object> queue = new ReferenceQueue<>();
  private static final AtomicLong keys = new AtomicLong();
  private static final List<Consumer<JSONObject>> listeners = new CopyOnWriteArrayList<>();

  /** Application leaks found so far, by signature. */
  private static final Map<String, JSONObject> leaks = new LinkedHashMap<>();

  private static volatile boolean auto = Boolean.getBoolean(AUTO_PROPERTY);
  private static volatile boolean analyzing;
  private static int analyses;
  private static int libraryLeaks;
  private static JSONObject last;
  private static ScheduledExecutorService worker;
  private static ScheduledFuture<?> scheduled;
  private static Method analysis;
  private static boolean installed;

  private LeakDetector() {}

  /** Watches the activities [app] destroys. Once a process. */
  public static synchronized void install(Application app) {
    if (installed) return;
    installed = true;
    // Its own class: the callbacks are the sandbox's Android types, which a plain JVM lacks.
    DestroyedActivities.register(app);
  }

  /** Called with each analysis's result, on the detector's thread. */
  public static void addListener(Consumer<JSONObject> listener) {
    listeners.add(listener);
  }

  /** Expects [object] to be garbage collected soon; [description] says why. */
  public static void watch(Object object, String description) {
    WatchedReference ref =
        new WatchedReference(object, queue, keys.incrementAndGet(), description, System.nanoTime());
    synchronized (watched) {
      forgetCollected();
      watched.add(ref);
      while (watched.size() > MAX_WATCHED) watched.remove(0);
    }
    if (auto) {
      Log.d(TAG, "Watching instance of " + ref.className + " (" + description + ")");
      worker().schedule(LeakDetector::checkWhenDue, retainedAfterMs, TimeUnit.MILLISECONDS);
    }
  }

  /** The {@code leaks} command, but a waited-for {@code analyze} ({@link #analyze}). */
  public static JSONObject command(JSONObject c) {
    String op = c.optString("op", "status");
    switch (op) {
      case "status":
        markRetained();
        return status();
      case "analyze":
        String hprof = c.optString("hprof", null);
        worker().execute(() -> analyzeWhenDue(hprof, null));
        analyzing = true;
        return status();
      case "clear":
        clear();
        return new Protocol.Json().put("cleared", true).object();
      default:
        throw new IllegalArgumentException("leaks op is status, analyze or clear, not " + op);
    }
  }

  /** Whether [c] asks for an analysis the reply waits for. */
  public static boolean waitsForAnalysis(JSONObject c) {
    return "analyze".equals(c.optString("op")) && c.optBoolean("wait", false);
  }

  /**
   * Analyses on the detector's thread, once the objects watched less than {@value
   * #RETAINED_AFTER_MS} ms ago are due, and hands [done] the result.
   */
  public static void analyze(JSONObject c, Consumer<JSONObject> done) {
    String hprof = c.optString("hprof", null);
    analyzing = true;
    worker().execute(() -> analyzeWhenDue(hprof, done));
  }

  // ---------------------------------------------------------------------------------------------

  private static synchronized ScheduledExecutorService worker() {
    if (worker == null) {
      worker =
          Executors.newSingleThreadScheduledExecutor(
              r -> {
                Thread t = new Thread(r, "leak-detector");
                t.setDaemon(true);
                return t;
              });
    }
    return worker;
  }

  /**
   * --detect-leaks: a watched object is due; analyse soon if any is retained and not yet analysed,
   * whether this check marked it or a {@code leaks status} did first. An analysis already pending
   * is postponed only for newly retained objects, so a stream of collected ones cannot starve it.
   */
  private static void checkWhenDue() {
    int newly = markRetained();
    int retained = unanalysed();
    if (retained == 0) return;
    synchronized (LeakDetector.class) {
      boolean pending = scheduled != null && !scheduled.isDone();
      if (pending && newly == 0) return;
      Log.d(
          TAG, retained + " retained object" + (retained == 1 ? "" : "s") + ", dumping the heap");
      if (pending) scheduled.cancel(false);
      scheduled =
          worker()
              .schedule(
                  () -> analyzeWhenDue(null, null), ANALYZE_AFTER_MS, TimeUnit.MILLISECONDS);
    }
  }

  /** Retained objects not yet in an analysis: an analysis removes the ones it dumped. */
  static int unanalysed() {
    int n = 0;
    synchronized (watched) {
      for (WatchedReference ref : watched) if (ref.retained && ref.get() != null) n++;
    }
    return n;
  }

  /** Collects garbage and marks the objects watched long enough and still there; newly marked. */
  static int markRetained() {
    collectGarbage();
    long now = System.nanoTime();
    int marked = 0;
    synchronized (watched) {
      forgetCollected();
      for (WatchedReference ref : watched) {
        if (ref.retained || ref.get() == null) continue;
        if (ref.ageMillis(now) >= retainedAfterMs) {
          ref.retained = true;
          marked++;
        }
      }
    }
    return marked;
  }

  /** As LeakCanary's {@code GcTrigger.Default}. */
  private static void collectGarbage() {
    Runtime.getRuntime().gc();
    try {
      // Time for the reference handler to enqueue the cleared references.
      Thread.sleep(100);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    Runtime.getRuntime().gc();
  }

  private static void forgetCollected() {
    Reference<?> ref;
    while ((ref = queue.poll()) != null) watched.remove(ref);
    watched.removeIf(r -> r.get() == null);
  }

  private static void analyzeWhenDue(String hprof, Consumer<JSONObject> done) {
    JSONObject result;
    try {
      long youngest = 0;
      synchronized (watched) {
        long now = System.nanoTime();
        for (WatchedReference ref : watched) {
          if (!ref.retained && ref.get() != null) {
            youngest = Math.max(youngest, retainedAfterMs - ref.ageMillis(now));
          }
        }
      }
      if (youngest > 0) Thread.sleep(youngest);
      markRetained();
      result = dumpAndAnalyze(hprof);
    } catch (Throwable t) {
      if (t instanceof InterruptedException) Thread.currentThread().interrupt();
      result = new Protocol.Json().put("analyzed", false).put("error", t.toString()).object();
      Log.e(TAG, "Leak analysis failed", t);
    } finally {
      analyzing = false;
    }
    for (Consumer<JSONObject> l : listeners) l.accept(result);
    if (done != null) done.accept(result);
  }

  private static JSONObject dumpAndAnalyze(String keep) throws Exception {
    List<WatchedReference> retained = new ArrayList<>();
    synchronized (watched) {
      for (WatchedReference ref : watched) if (ref.retained) retained.add(ref);
    }
    if (retained.isEmpty()) {
      return new Protocol.Json()
          .put("analyzed", false)
          .put(
              "reason",
              analyses == 0
                  ? "nothing retained"
                  : "nothing retained since the last analysis (`leaks` lists the leaks found)")
          .put("watching", watchingCount())
          .object();
    }
    Method analyze = analysis();
    Path dir = keep == null ? Files.createTempDirectory("simulator-leaks") : null;
    Path file = keep == null ? dir.resolve("heap.hprof") : Path.of(keep).toAbsolutePath();
    long dumpStart = System.nanoTime();
    try {
      // The watched references are in the dump: `retained` holds them until it is written.
      SimulatorShadowDebug.dump(file);
      long dumpMillis = (System.nanoTime() - dumpStart) / 1_000_000;
      @SuppressWarnings("unchecked")
      Map<String, Object> found =
          (Map<String, Object>)
              analyze.invoke(null, file.toString(), WatchedReference.class.getName());
      JSONObject result = toJson(found);
      if (!result.has("error")) {
        // As LeakCanary, what an analysis saw is not reported again by the next. A failed one
        // keeps them watched, so `leaks analyze` can try again.
        synchronized (watched) {
          watched.removeAll(retained);
        }
      }
      result.put("analyzed", !result.has("error"));
      result.put("dumpMillis", dumpMillis);
      if (keep != null) result.put("heapDump", file.toString());
      record(result);
      log(result);
      return result;
    } catch (InvocationTargetException e) {
      throw e.getCause() instanceof Exception ex ? ex : e;
    } finally {
      if (keep == null) {
        Files.deleteIfExists(file);
        Files.deleteIfExists(dir);
      }
    }
  }

  private static synchronized void record(JSONObject result) throws org.json.JSONException {
    analyses++;
    last = result;
    JSONArray app = result.optJSONArray("applicationLeaks");
    for (int i = 0; app != null && i < app.length(); i++) {
      JSONObject leak = app.getJSONObject(i);
      String signature = leak.optString("signature");
      JSONObject seen = leaks.get(signature);
      int count = leak.optInt("count", 1);
      if (seen == null) {
        seen =
            new Protocol.Json()
                .put("signature", signature)
                .put("shortDescription", leak.optString("shortDescription"))
                .put("className", leak.optString("className"))
                .put("count", 0)
                .object();
        leaks.put(signature, seen);
      }
      seen.put("count", seen.getInt("count") + count);
      if (leak.has("retainedBytes")) seen.put("retainedBytes", leak.get("retainedBytes"));
    }
    JSONArray library = result.optJSONArray("libraryLeaks");
    if (library != null) libraryLeaks += library.length();
  }

  /** The result in logcat, as LeakCanary's own {@code HeapAnalysisSuccess} log. */
  private static void log(JSONObject result) {
    if (result.has("error")) {
      Log.e(TAG, "Leak analysis failed: " + result.optString("error"));
      return;
    }
    JSONArray app = result.optJSONArray("applicationLeaks");
    JSONArray library = result.optJSONArray("libraryLeaks");
    int appCount = app == null ? 0 : app.length();
    int libraryCount = library == null ? 0 : library.length();
    Log.i(
        TAG,
        appCount
            + " APPLICATION LEAK"
            + (appCount == 1 ? "" : "S")
            + ", "
            + libraryCount
            + " LIBRARY LEAK"
            + (libraryCount == 1 ? "" : "S")
            + " ("
            + result.optInt("retainedObjects")
            + " retained, analysis "
            + result.optLong("analysisMillis")
            + " ms)");
    for (int i = 0; i < appCount; i++) {
      JSONObject leak = app.optJSONObject(i);
      Log.w(
          TAG,
          "APPLICATION LEAK "
              + leak.optString("shortDescription")
              + " (signature "
              + leak.optString("signature")
              + ")\n"
              + leak.optString("trace"));
    }
    for (int i = 0; i < libraryCount; i++) {
      JSONObject leak = library.optJSONObject(i);
      Log.i(
          TAG,
          "LIBRARY LEAK "
              + leak.optString("shortDescription")
              + ": "
              + leak.optString("library")
              + "\n"
              + leak.optString("trace"));
    }
  }

  static JSONObject toJson(Map<String, Object> map) throws org.json.JSONException {
    JSONObject out = new JSONObject();
    for (Map.Entry<String, Object> e : map.entrySet()) out.put(e.getKey(), toJsonValue(e.getValue()));
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Object toJsonValue(Object value) throws org.json.JSONException {
    if (value == null) return JSONObject.NULL;
    if (value instanceof Map<?, ?> m) return toJson((Map<String, Object>) m);
    if (value instanceof List<?> list) {
      JSONArray array = new JSONArray();
      for (Object item : list) array.put(toJsonValue(item));
      return array;
    }
    return value;
  }

  /** Shark's {@code LeakAnalysis.analyze(String, String)}, from {@code lib-leaks/}. */
  private static synchronized Method analysis() throws ReflectiveOperationException {
    if (analysis != null) return analysis;
    List<File> jars = jars();
    if (jars.isEmpty()) {
      throw new IllegalStateException(
          "no leak analyzer: lib-leaks/ beside lib-simulator/, or -D" + DIR_PROPERTY);
    }
    List<URL> urls = new ArrayList<>();
    for (File jar : jars) {
      try {
        urls.add(jar.toURI().toURL());
      } catch (MalformedURLException e) {
        throw new IllegalStateException(e);
      }
    }
    // The platform's loader as parent: nothing of the sandbox's, or the app's, reaches Shark.
    ClassLoader loader =
        new URLClassLoader("leak-analysis", urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
    analysis = loader.loadClass(ANALYSIS_CLASS).getMethod("analyze", String.class, String.class);
    return analysis;
  }

  /** {@code lib-leaks/}'s jars: [DIR_PROPERTY]'s, else beside the class path's lib-simulator/. */
  static List<File> jars() {
    File dir = null;
    String property = System.getProperty(DIR_PROPERTY);
    if (property != null && !property.isEmpty()) {
      dir = new File(property);
    } else {
      for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
        File parent = new File(entry).getAbsoluteFile().getParentFile();
        if (parent != null && parent.getName().equals("lib-simulator")) {
          dir = new File(parent.getParentFile(), "lib-leaks");
          break;
        }
      }
    }
    List<File> jars = new ArrayList<>();
    File[] files = dir == null ? null : dir.listFiles();
    if (files == null) return jars;
    for (File f : files) if (f.isFile() && f.getName().endsWith(".jar")) jars.add(f);
    jars.sort(null);
    return jars;
  }

  private static int watchingCount() {
    synchronized (watched) {
      int n = 0;
      for (WatchedReference ref : watched) if (!ref.retained && ref.get() != null) n++;
      return n;
    }
  }

  static synchronized JSONObject status() {
    JSONArray retained = new JSONArray();
    int pending = 0;
    long now = System.nanoTime();
    synchronized (watched) {
      for (WatchedReference ref : watched) {
        if (ref.get() == null) continue;
        if (ref.retained) {
          retained.put(
              new Protocol.Json()
                  .put("key", ref.key)
                  .put("className", ref.className)
                  .put("description", ref.description)
                  .put("ageMs", ref.ageMillis(now))
                  .object());
        } else {
          pending++;
        }
      }
    }
    JSONArray found = new JSONArray();
    for (JSONObject leak : leaks.values()) found.put(leak);
    return new Protocol.Json()
        .put("auto", auto)
        .put("analyzing", analyzing)
        .put("pending", pending)
        .put("retained", retained)
        .put("analyses", analyses)
        .put("leaks", found)
        .put("libraryLeaks", libraryLeaks)
        .put("last", last)
        .object();
  }

  static synchronized void clear() {
    synchronized (watched) {
      watched.clear();
    }
    leaks.clear();
    libraryLeaks = 0;
    analyses = 0;
    last = null;
  }

  /** For tests: watched objects, newest last. */
  static List<WatchedReference> watched() {
    synchronized (watched) {
      return new ArrayList<>(watched);
    }
  }

  /** For tests. */
  static void auto(boolean on) {
    auto = on;
  }
}
