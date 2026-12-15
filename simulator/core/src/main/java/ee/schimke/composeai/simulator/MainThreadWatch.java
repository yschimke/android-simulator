package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;

/**
 * Watches the main thread for an ANR, and for {@code anr.main-stall} and {@code
 * anr.main-thread-blocking}. A
 * watchdog thread samples its stack every {@link #SAMPLE_EVERY_MS}, whatever it is running: the
 * app's messages, or the simulator's own turn, which calls into the app too (an activity's {@code
 * onCreate} as it starts, a tap's click handler). Each sample is judged by {@link #classify}: app
 * code, app code blocked (I/O, a sleep, a wait, a lock), Robolectric instrumenting a class as it is
 * first loaded (neither), or anything else (idle, the framework drawing, the simulator's own work).
 *
 * <p>Wall time, not the simulated clock: the simulated clock is held in step with it ({@link
 * SimulatorControl}), and a stall is a stall either way. Times are not a device's, so the threshold
 * is generous and the stack, not the number, is the finding.
 *
 * <p>The ANR needs no rule turned on: app code that keeps the main loop from turning for {@link
 * #anrMs} is reported once, with the main thread's stack, as a device declares an ANR when input
 * waits five seconds ({@link Anr}).
 */
final class MainThreadWatch {

  static final long SAMPLE_EVERY_MS = 50;
  static final long STALL_MS = 2_000;

  /** What a device waits before it declares an app not responding to input. */
  static final long DEFAULT_ANR_MS = 5_000;

  /** {@code --anr-timeout}, in milliseconds; 0 turns the ANR report off. */
  static final String ANR_PROPERTY = "composeai.simulator.anrMs";

  /** {@link #ANR_PROPERTY}'s value, or {@link #DEFAULT_ANR_MS} when it is unset or not a number. */
  static long anrMs() {
    try {
      return Math.max(0, Long.parseLong(System.getProperty(ANR_PROPERTY, "")));
    } catch (NumberFormatException e) {
      return DEFAULT_ANR_MS;
    }
  }

  /** An ANR: how long the main loop has not turned, where the app is, and the thread's stack. */
  static final class Anr {
    final long ms;
    final StackTraceElement appFrame;

    /** What the app waits on (I/O, a sleep, a lock), or null when it is running. */
    final String reason;

    final StackTraceElement[] stack;

    Anr(long ms, StackTraceElement appFrame, String reason, StackTraceElement[] stack) {
      this.ms = ms;
      this.appFrame = appFrame;
      this.reason = reason;
      this.stack = stack;
    }

    /** The {@code error} event's body, in the shape a crash's has ({@code kind: anr}). */
    org.json.JSONObject toJson(String packageName) {
      return new Protocol.Json()
          .put("kind", "anr")
          .put(
              "message",
              "ANR in "
                  + packageName
                  + ": the main thread has not answered for "
                  + ms
                  + " ms, in "
                  + appFrame
                  + (reason == null ? "" : " (" + reason + ")"))
          .put("thread", "main")
          .put("ms", ms)
          .put("frame", appFrame.toString())
          .put("reason", reason)
          .put("stack", frames(stack, 64))
          .object();
    }
  }

  enum Kind {
    /** Not the app's doing: idle, the framework drawing, the simulator's own work. */
    OTHER,
    /** Robolectric instrumenting a class the app is loading: slow here, not on a device. */
    LOADING,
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
      if (startsWithAny(frame, LOADING)) return new Verdict(Kind.LOADING, stack[app], null);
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
  private final long anrMs;
  private final java.util.function.Consumer<Anr> onAnr;
  private Thread watchdog;

  /** Turns of the main loop so far: the main thread counts, the watchdog reads. */
  private volatile long turns;

  // The current run of samples in app code with the loop not turning: the watchdog's.
  private long anrHeldMs = -1;
  private long anrTurn;
  private long anrLastAt;
  private boolean anrLastWasApp;
  private boolean anrReported;

  // The current run of samples in app code: only the watchdog thread touches these.
  private long runMs = -1;
  private long lastAt;
  private boolean lastWasApp;
  private StackTraceElement runFrame;
  private boolean runReported;
  private StackTraceElement lastBlocking;

  MainThreadWatch(Thread main, String packageName) {
    this(main, packageName, 0, anr -> {});
  }

  /** Also reports an ANR to [onAnr], on the watchdog's thread, after [anrMs] (0: never). */
  MainThreadWatch(
      Thread main, String packageName, long anrMs, java.util.function.Consumer<Anr> onAnr) {
    this.main = main;
    this.appPrefixes = appPrefixes(packageName);
    this.anrMs = anrMs;
    this.onAnr = onAnr;
  }

  /** The main loop turned: whatever the app was doing, it gave the thread back. */
  void turned() {
    turns++;
  }

  /**
   * Judges one sample taken at [nowMs] for an ANR: app code on the main thread in every sample
   * since the loop's turn [turn], for {@link #anrMs} in all. Reported once per run. Class loading
   * neither breaks a run nor adds to it, as for a stall.
   */
  void anrSample(StackTraceElement[] stack, Thread.State state, long nowMs, long turn) {
    if (anrMs <= 0) return;
    Verdict verdict = classify(stack, state, appPrefixes);
    if (verdict.kind == Kind.LOADING) {
      anrLastWasApp = false;
      return;
    }
    if (verdict.kind == Kind.OTHER) {
      anrHeldMs = -1;
      return;
    }
    if (anrHeldMs < 0 || turn != anrTurn) {
      anrHeldMs = SAMPLE_EVERY_MS;
      anrTurn = turn;
      anrReported = false;
    } else {
      anrHeldMs += anrLastWasApp ? nowMs - anrLastAt : SAMPLE_EVERY_MS;
    }
    anrLastAt = nowMs;
    anrLastWasApp = true;
    if (!anrReported && anrHeldMs >= anrMs) {
      anrReported = true;
      onAnr.accept(new Anr(anrHeldMs, verdict.appFrame, verdict.reason, stack));
    }
  }

  /** Starts sampling the main thread, once. */
  void start() {
    if (watchdog != null) return;
    watchdog =
        new Thread(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  Thread.sleep(SAMPLE_EVERY_MS);
                } catch (InterruptedException e) {
                  return;
                }
                Findings findings = Findings.current();
                boolean rules =
                    findings != null
                        && (findings.on("anr.main-stall")
                            || findings.on("anr.main-thread-blocking"));
                if (!rules) {
                  runMs = -1;
                  lastBlocking = null;
                  if (anrMs <= 0) continue;
                }
                StackTraceElement[] stack = main.getStackTrace();
                Thread.State state = main.getState();
                long now = System.nanoTime() / 1_000_000;
                try {
                  anrSample(stack, state, now, turns);
                } catch (Throwable t) {
                  // A report that fails must not end the watch.
                  System.err.println("simulator: could not report an ANR: " + t);
                }
                if (rules) sample(stack, state, now);
              }
            },
            "simulator-findings-watchdog");
    watchdog.setDaemon(true);
    watchdog.start();
  }

  /**
   * Judges one sample taken at [nowMs]. A run of samples in app code that adds up to {@link
   * #STALL_MS} is a stall, reported while it goes on, as an ANR is; the same blocking call in two
   * samples running is a blocking finding. Class loading neither breaks a run nor adds to it: only
   * the time from one app sample to the next counts, and a sample's interval after loading.
   */
  void sample(StackTraceElement[] stack, Thread.State state, long nowMs) {
    Verdict verdict = classify(stack, state, appPrefixes);
    if (verdict.kind == Kind.LOADING) {
      lastWasApp = false;
      return;
    }
    if (verdict.kind == Kind.OTHER) {
      runMs = -1;
      lastBlocking = null;
      return;
    }
    if (runMs < 0) {
      runMs = SAMPLE_EVERY_MS;
      runFrame = verdict.appFrame;
      runReported = false;
    } else {
      runMs += lastWasApp ? nowMs - lastAt : SAMPLE_EVERY_MS;
    }
    lastAt = nowMs;
    lastWasApp = true;
    long held = runMs;
    if (!runReported && held >= STALL_MS) {
      runReported = true;
      Findings.report(
          "anr.main-stall",
          runFrame.toString(),
          String.format(
              java.util.Locale.ROOT,
              "app code has held the main thread for %.1f s, now in %s",
              held / 1000.0,
              verdict.appFrame),
          "medium",
          new Protocol.Json()
              .put("ms", held)
              .put("startedIn", runFrame.toString())
              .put("stack", frames(stack, 30))
              .object());
    }
    if (verdict.kind != Kind.BLOCKING) {
      lastBlocking = null;
      return;
    }
    // Twice running: a call that blocks for a sample interval or more, not one caught in passing.
    boolean again = verdict.appFrame.equals(lastBlocking);
    lastBlocking = verdict.appFrame;
    if (!again) return;
    Findings.report(
        "anr.main-thread-blocking",
        verdict.appFrame.toString(),
        verdict.appFrame + " blocks the main thread: " + verdict.reason,
        "high",
        new Protocol.Json().put("reason", verdict.reason).put("stack", frames(stack, 30)).object());
  }

  void stop() {
    if (watchdog != null) watchdog.interrupt();
  }
}
