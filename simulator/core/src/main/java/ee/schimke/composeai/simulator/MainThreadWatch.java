package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;

/**
 * Watches the main thread between the simulator's loop turns for {@code anr.main-stall} and {@code
 * anr.main-thread-blocking}. Robolectric runs the app's messages, and draws, between two {@link
 * #turnEnded} calls; a watchdog thread samples the main thread's stack while that gap is longer
 * than {@link #SAMPLE_AFTER_MS}, and each sample is judged by {@link #classify}: app code, app code
 * blocked (I/O, a sleep, a wait, a lock), or something to leave alone (Robolectric instrumenting a
 * class as it is first loaded, the framework drawing).
 *
 * <p>Wall time, not the simulated clock: the simulated clock is held in step with it ({@link
 * SimulatorControl}), and a stall is a stall either way. Times are not a device's, so the threshold
 * is generous and the stack, not the number, is the finding.
 */
final class MainThreadWatch {

  static final long SAMPLE_AFTER_MS = 100;
  static final long SAMPLE_EVERY_MS = 50;
  static final long STALL_MS = 2_000;

  enum Kind {
    /** Not the app's doing: idle, class loading, the framework drawing. */
    OTHER,
    /** App code running. */
    APP,
    /** App code waiting on I/O, a sleep, or a lock. */
    BLOCKING
  }

  /** One sample's verdict: its kind, the app frame it is about, and what blocks it. */
  static final class Verdict {
    final Kind kind;
    final StackTraceElement appFrame;
    final String reason;

    Verdict(Kind kind, StackTraceElement appFrame, String reason) {
      this.kind = kind;
      this.appFrame = appFrame;
      this.reason = reason;
    }
  }

  private static final String[] LOADING = {
    "org.robolectric.internal.bytecode.",
    "org.robolectric.internal.AndroidSandbox",
    "java.lang.ClassLoader.loadClass",
    "java.lang.ClassLoader.defineClass",
    "java.net.URLClassLoader",
    "jdk.internal.loader.",
  };

  private static final String[] IO = {
    "java.io.FileInputStream.",
    "java.io.FileOutputStream.",
    "java.io.RandomAccessFile.",
    "java.io.UnixFileSystem.",
    "java.io.WinNTFileSystem.",
    "sun.nio.ch.",
    "sun.nio.fs.",
    "java.nio.file.Files.",
    "java.net.Socket",
    "java.net.InetAddress",
    "java.net.PlainSocketImpl",
    "sun.net.",
    "android.database.sqlite.",
    "androidx.sqlite.",
    "android.app.SharedPreferencesImpl.awaitLoadedLocked",
  };

  private static final String[] WAITING = {
    "java.lang.Thread.sleep",
    "android.os.SystemClock.sleep",
    "java.lang.Object.wait",
    "jdk.internal.misc.Unsafe.park",
    "sun.misc.Unsafe.park",
    "java.util.concurrent.locks.LockSupport.park",
  };

  /**
   * Judges one stack of the main thread. [appPrefixes] are the app's own packages (with a trailing
   * dot); a frame in one of them is the app's.
   */
  static Verdict classify(StackTraceElement[] stack, Thread.State state, List<String> appPrefixes) {
    int app = -1;
    for (int i = 0; i < stack.length; i++) {
      if (isApp(stack[i].getClassName(), appPrefixes)) {
        app = i;
        break;
      }
    }
    if (app < 0) return new Verdict(Kind.OTHER, null, null);
    // Above the app's frame: what it called into.
    for (int i = 0; i < app; i++) {
      String frame = stack[i].getClassName() + "." + stack[i].getMethodName();
      if (startsWithAny(frame, LOADING)) return new Verdict(Kind.OTHER, stack[app], null);
    }
    for (int i = 0; i < app; i++) {
      String frame = stack[i].getClassName() + "." + stack[i].getMethodName();
      if (startsWithAny(frame, IO))
        return new Verdict(Kind.BLOCKING, stack[app], "I/O in " + frame);
      if (startsWithAny(frame, WAITING)) {
        return new Verdict(Kind.BLOCKING, stack[app], "waiting in " + frame);
      }
    }
    if (state == Thread.State.BLOCKED) {
      return new Verdict(Kind.BLOCKING, stack[app], "blocked on a lock");
    }
    return new Verdict(Kind.APP, stack[app], null);
  }

  static boolean isApp(String className, List<String> appPrefixes) {
    for (String prefix : appPrefixes) if (className.startsWith(prefix)) return true;
    return false;
  }

  private static boolean startsWithAny(String value, String[] prefixes) {
    for (String prefix : prefixes) if (value.startsWith(prefix)) return true;
    return false;
  }

  /**
   * The app's packages, from its package name: the name itself and its first two parts ({@code
   * com.example.app} gives {@code com.example.app.} and {@code com.example.}), which covers an app
   * whose code lives beside its application id.
   */
  static List<String> appPrefixes(String packageName) {
    List<String> prefixes = new ArrayList<>();
    prefixes.add(packageName + ".");
    String[] parts = packageName.split("\\.");
    if (parts.length > 2) prefixes.add(parts[0] + "." + parts[1] + ".");
    // Never the framework's or the simulator's own.
    prefixes.removeIf(
        p ->
            p.equals("android.")
                || p.equals("androidx.")
                || p.equals("com.android.")
                || p.equals("com.google.")
                || p.equals("ee.schimke."));
    return prefixes;
  }

  static JSONArray frames(StackTraceElement[] stack, int max) {
    JSONArray frames = new JSONArray();
    for (int i = 0; i < stack.length && i < max; i++) frames.put(stack[i].toString());
    return frames;
  }

  private final Thread main;
  private final List<String> appPrefixes;
  private final Object lock = new Object();
  private volatile long turnEndedAt = -1;
  private volatile boolean inTurn = true;
  private Thread watchdog;

  // The current gap's samples, under [lock].
  private long appMs;
  private StackTraceElement[] longestStack;
  private StackTraceElement stallFrame;
  private long gapStart;

  MainThreadWatch(Thread main, String packageName) {
    this.main = main;
    this.appPrefixes = appPrefixes(packageName);
  }

  /** The main thread has started a loop turn: what ran since the last one has finished. */
  void turnStarted() {
    inTurn = true;
    long start;
    long app;
    StackTraceElement[] stack;
    StackTraceElement frame;
    synchronized (lock) {
      start = gapStart;
      app = appMs;
      stack = longestStack;
      frame = stallFrame;
      appMs = 0;
      longestStack = null;
      stallFrame = null;
    }
    if (app >= STALL_MS && frame != null) {
      long gap = System.nanoTime() / 1_000_000 - start;
      Findings.report(
          "anr.main-stall",
          frame.toString(),
          String.format(
              java.util.Locale.ROOT,
              "app code held the main thread for %.1f s, in %s",
              gap / 1000.0,
              frame),
          "medium",
          new Protocol.Json()
              .put("ms", gap)
              .put("appMs", app)
              .put("stack", frames(stack, 30))
              .object());
    }
  }

  /** The main thread has finished a loop turn and goes back to the app's messages. */
  void turnEnded() {
    long now = System.nanoTime() / 1_000_000;
    synchronized (lock) {
      gapStart = now;
    }
    turnEndedAt = now;
    inTurn = false;
    if (watchdog == null) start();
  }

  private void start() {
    watchdog =
        new Thread(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  Thread.sleep(SAMPLE_EVERY_MS);
                } catch (InterruptedException e) {
                  return;
                }
                sample();
              }
            },
            "simulator-findings-watchdog");
    watchdog.setDaemon(true);
    watchdog.start();
  }

  private void sample() {
    if (inTurn) return;
    long since = turnEndedAt;
    long now = System.nanoTime() / 1_000_000;
    if (since < 0 || now - since < SAMPLE_AFTER_MS) return;
    Findings findings = Findings.current();
    if (findings == null
        || !(findings.on("anr.main-stall") || findings.on("anr.main-thread-blocking"))) {
      return;
    }
    StackTraceElement[] stack = main.getStackTrace();
    Thread.State state = main.getState();
    // The turn may have started while the stack was read: then the stack is the simulator's.
    if (inTurn || turnEndedAt != since) return;
    Verdict verdict = classify(stack, state, appPrefixes);
    if (verdict.kind == Kind.OTHER) return;
    synchronized (lock) {
      appMs += SAMPLE_EVERY_MS;
      if (longestStack == null || verdict.kind == Kind.BLOCKING) {
        longestStack = stack;
        stallFrame = verdict.appFrame;
      }
    }
    if (verdict.kind == Kind.BLOCKING) {
      Findings.report(
          "anr.main-thread-blocking",
          verdict.appFrame.toString(),
          verdict.appFrame + " blocks the main thread: " + verdict.reason,
          "high",
          new Protocol.Json()
              .put("reason", verdict.reason)
              .put("stack", frames(stack, 30))
              .object());
    }
  }

  void stop() {
    if (watchdog != null) watchdog.interrupt();
  }
}
