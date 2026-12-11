package ee.schimke.composeai.simulator;

import android.util.Log;
import ee.schimke.composeai.simulator.errors.ErrorReport;
import java.util.ArrayList;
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

  /** ShadowLog entries before this were counted before the last clear. */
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

  /** ErrorReport's entries, with the app's error logs since the last clear among the app's. */
  static List<ErrorReport.Entry> entries() {
    List<ErrorReport.Entry> reported = ErrorReport.entries();
    Map<List<String>, long[]> logged = new LinkedHashMap<>();
    List<ShadowLog.LogItem> logs;
    try {
      logs = ShadowLog.getLogs();
    } catch (RuntimeException e) {
      logs = List.of();
    }
    int from;
    synchronized (AppErrors.class) {
      // A logcat clear empties ShadowLog: what it has now is all since.
      if (logs.size() < logCursor) logCursor = 0;
      from = logCursor;
    }
    for (int i = from; i < logs.size(); i++) {
      ShadowLog.LogItem item = logs.get(i);
      if (item.type < Log.ERROR) continue;
      String message =
          (String.valueOf(item.msg) + (item.throwable == null ? "" : ": " + item.throwable))
              .strip();
      logged.computeIfAbsent(List.of(String.valueOf(item.tag), message), k -> new long[1])[0]++;
    }
    List<ErrorReport.Entry> all = new ArrayList<>();
    for (ErrorReport.Entry e : reported) {
      long[] more =
          e.source().equals(ErrorReport.APP) ? logged.remove(List.of(e.area(), e.message())) : null;
      all.add(
          more == null
              ? e
              : new ErrorReport.Entry(e.source(), e.area(), e.message(), e.count() + more[0]));
    }
    for (Map.Entry<List<String>, long[]> e : logged.entrySet()) {
      all.add(
          new ErrorReport.Entry(
              ErrorReport.APP, e.getKey().get(0), e.getKey().get(1), e.getValue()[0]));
    }
    return all;
  }

  static void clear() {
    ErrorReport.clear();
    int size;
    try {
      size = ShadowLog.getLogs().size();
    } catch (RuntimeException e) {
      size = 0;
    }
    synchronized (AppErrors.class) {
      logCursor = size;
    }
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
