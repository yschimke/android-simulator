package ee.schimke.composeai.simulator;

import android.os.SystemClock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The app's {@code android.os.Trace} sections ({@code androidx.tracing} calls them too) with the
 * time each began and ended on both clocks, while a {@code capture} records them. Fed by {@code
 * SimulatorShadowTrace}; nothing is kept while nobody records.
 */
public final class TraceLog {

  /** At most this many sections per recording; later ones are counted, not kept. */
  static final int MAX_SECTIONS = 20_000;

  /** A section: begun at {@code beginUptimeMs}, ended at {@code endUptimeMs} (-1 while open). */
  public static final class Section {
    public final String name;
    public final String thread;
    public final boolean async;
    public final long beginUptimeMs;
    public final long beginWallNanos;
    public long endUptimeMs = -1;
    public long endWallNanos = -1;

    Section(String name, String thread, boolean async, long uptimeMs, long wallNanos) {
      this.name = name;
      this.thread = thread;
      this.async = async;
      this.beginUptimeMs = uptimeMs;
      this.beginWallNanos = wallNanos;
    }
  }

  private static final ThreadLocal<Deque<Section>> open =
      ThreadLocal.withInitial(ArrayDeque::new);
  private static final Map<String, Section> openAsync = new HashMap<>();
  private static List<Section> recording;
  private static int dropped;

  /** Set while the simulator itself works on a thread: its own sections are not the app's. */
  private static final ThreadLocal<Boolean> muted = ThreadLocal.withInitial(() -> false);

  private TraceLog() {}

  /** Starts keeping sections, dropping any earlier recording. */
  public static synchronized void start() {
    recording = new ArrayList<>();
    dropped = 0;
    openAsync.clear();
  }

  /** Stops keeping sections and returns those begun since {@link #start}, in begin order. */
  public static synchronized List<Section> stop() {
    List<Section> out = recording == null ? List.of() : recording;
    recording = null;
    openAsync.clear();
    return out;
  }

  /** The sections begun since {@link #start} and not over the limit, so far. */
  public static synchronized List<Section> snapshot() {
    return recording == null ? List.of() : new ArrayList<>(recording);
  }

  /**
   * Runs [work] with this thread's sections left out: the capture's own screenshots and semantics
   * reads lay out text and walk accessibility nodes, which trace sections of their own.
   */
  public static <T> T muted(java.util.function.Supplier<T> work) {
    boolean was = muted.get();
    muted.set(true);
    try {
      return work.get();
    } finally {
      muted.set(was);
    }
  }

  /** Sections begun but not kept, over {@link #MAX_SECTIONS}. */
  public static synchronized int dropped() {
    return dropped;
  }

  public static void begin(String name) {
    Section s = newSection(name, false);
    // Pushed even when not kept (null), so that its end pops the right one.
    open.get().push(s == null ? NONE : s);
  }

  public static void end() {
    Deque<Section> stack = open.get();
    Section s = stack.poll();
    if (s != null && s != NONE) close(s);
  }

  public static void beginAsync(String name, int cookie) {
    Section s = newSection(name, true);
    if (s == null) return;
    synchronized (TraceLog.class) {
      openAsync.put(name + "\u0000" + cookie, s);
    }
  }

  public static void endAsync(String name, int cookie) {
    Section s;
    synchronized (TraceLog.class) {
      s = openAsync.remove(name + "\u0000" + cookie);
    }
    if (s != null) close(s);
  }

  private static final Section NONE = new Section("", "", false, 0, 0);

  private static Section newSection(String name, boolean async) {
    synchronized (TraceLog.class) {
      if (recording == null || muted.get()) return null;
      if (recording.size() >= MAX_SECTIONS) {
        dropped++;
        return null;
      }
      Section s =
          new Section(
              name == null ? "" : name,
              Thread.currentThread().getName(),
              async,
              SystemClock.uptimeMillis(),
              System.nanoTime());
      recording.add(s);
      return s;
    }
  }

  private static void close(Section s) {
    long uptime = SystemClock.uptimeMillis();
    long wall = System.nanoTime();
    synchronized (TraceLog.class) {
      s.endUptimeMs = uptime;
      s.endWallNanos = wall;
    }
  }
}
