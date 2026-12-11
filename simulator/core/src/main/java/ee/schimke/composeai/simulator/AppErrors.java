package ee.schimke.composeai.simulator;

import android.util.Log;
import ee.schimke.composeai.simulator.errors.ErrorReport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.shadows.ShadowLog;

/**
 * The {@code errors} command: the run's {@link ErrorReport}, with the app's own errors added — its
 * error and fatal {@code android.util.Log} calls (from {@link ShadowLog}, as {@code logcat *:E}
 * shows them) and its uncaught exceptions. Native code's error logs reach ErrorReport through
 * liblog.so. {@code op: clear} starts the report again; the JVM prints it as it exits, however
 * the run ends ({@code quit}, the control channel closing, the app's own exit).
 */
final class AppErrors {

  /** Lines the end-of-run summary shows; the command lists all. */
  static final int SUMMARY_LINES = 25;

  private static boolean installed;

  private static final java.util.concurrent.atomic.AtomicBoolean printed =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** ShadowLog entries before this are already in the report. */
  private static int logCursor;

  private AppErrors() {}

  /** Counts the app's uncaught exceptions, and prints the summary at exit. Once. */
  static synchronized void install() {
    if (installed) return;
    installed = true;
    Runtime.getRuntime().addShutdownHook(new Thread(AppErrors::printSummary, "error-report"));
    Thread.UncaughtExceptionHandler next = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, error) -> {
          ErrorReport.app("uncaught", error + " (thread " + thread.getName() + ")");
          if (next != null) next.uncaughtException(thread, error);
        });
  }

  static JSONObject command(JSONObject c) {
    String op = c.optString("op", "list");
    switch (op) {
      case "list":
        return report(c.optInt("max", Integer.MAX_VALUE));
      case "clear":
        clear();
        return new Protocol.Json().put("cleared", true).object();
      default:
        throw new IllegalArgumentException("errors op is list or clear, not " + op);
    }
  }

  private static JSONObject report(int max) {
    List<ErrorReport.Entry> entries = entries();
    JSONArray list = new JSONArray();
    Map<String, Integer> counts = new LinkedHashMap<>();
    counts.put(ErrorReport.SIMULATOR, 0);
    counts.put(ErrorReport.NETWORK, 0);
    counts.put(ErrorReport.APP, 0);
    int index = 0;
    for (ErrorReport.Entry e : entries) {
      counts.merge(e.source(), 1, Integer::sum);
      if (index++ >= max) continue;
      list.put(
          new Protocol.Json()
              .put("source", e.source())
              .put("area", e.area())
              .put("message", e.message())
              .put("count", e.count())
              .object());
    }
    Protocol.Json countJson = new Protocol.Json();
    for (Map.Entry<String, Integer> count : counts.entrySet()) {
      countJson.put(count.getKey(), count.getValue());
    }
    long dropped = ErrorReport.dropped();
    return new Protocol.Json()
        .put("errors", list)
        .put("counts", countJson.object())
        .put("truncated", entries.size() > max)
        .put("dropped", dropped)
        .put("summary", new JSONArray(ErrorReport.summary(entries, dropped, SUMMARY_LINES)))
        .object();
  }

  /** ErrorReport's entries, with the app's error logs collected up to now. */
  static List<ErrorReport.Entry> entries() {
    collect();
    return ErrorReport.entries();
  }

  /**
   * Adds the app's error and assert logs since the last call to the report, which keeps them: a
   * logcat clear, or a log cut short, loses nothing already collected.
   */
  static synchronized void collect() {
    List<ShadowLog.LogItem> logs;
    try {
      logs = ShadowLog.getLogs();
    } catch (RuntimeException e) {
      return;
    }
    // Shorter than last time: cleared by something else (the app's own test helpers). All new.
    if (logs.size() < logCursor) logCursor = 0;
    for (int i = logCursor; i < logs.size(); i++) {
      ShadowLog.LogItem item = logs.get(i);
      if (item.type < Log.ERROR) continue;
      String message =
          String.valueOf(item.msg) + (item.throwable == null ? "" : ": " + item.throwable);
      ErrorReport.app(String.valueOf(item.tag), message);
    }
    logCursor = logs.size();
  }

  /** Before {@code logcat -c} empties ShadowLog: collect what it holds, and start again at 0. */
  static synchronized void beforeLogCleared() {
    collect();
    logCursor = 0;
  }

  static synchronized void clear() {
    collect();
    ErrorReport.clear();
  }

  /** The end-of-run summary on stderr; nothing when the run had no errors. */
  static void printSummary() {
    if (!printed.compareAndSet(false, true)) return;
    List<ErrorReport.Entry> entries;
    try {
      entries = entries();
    } catch (RuntimeException | LinkageError e) {
      return; // exiting mid-way: no report rather than a stack trace
    }
    for (String line : ErrorReport.summary(entries, ErrorReport.dropped(), SUMMARY_LINES)) {
      System.err.println(line);
    }
  }
}
