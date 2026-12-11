package ee.schimke.composeai.simulator.errors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * The run's error report: every distinct error the run hit, with how often, so that a fix starts
 * from one list rather than from a log. See docs/design/SIMULATOR_ERRORS.md.
 *
 * <p>Three sources:
 *
 * <ul>
 *   <li>{@link #SIMULATOR}: what the simulator refused, or failed to do, for the app — a library
 *       that would not load, an API with nothing behind it, a stand-in saying no;
 *   <li>{@link #NETWORK}: a host the app could not resolve or reach, on the host's real network
 *       (a connection the simulated network refuses on purpose is not one);
 *   <li>{@link #APP}: the app's own error and fatal logs, and its uncaught exceptions.
 * </ul>
 *
 * Each entry is a source, an area (a library, an API, a log tag) and a message; the same three
 * again only count. A simulator or network error is printed to stderr the first time, as {@code
 * android-simulator: <area>: <message>}; an app's already was, by the app. Native code reports to
 * libbionicloader.so (host-natives/bionic/report.h), read through {@link #nativeSource}.
 *
 * <p>Kept out of Robolectric's sandbox, as the {@code net} package is, so the launcher, the
 * sandbox and the shadows share one copy.
 */
public final class ErrorReport {

  public static final String SIMULATOR = "simulator";
  public static final String NETWORK = "network";
  public static final String APP = "app";

  /** Distinct errors kept; past this only {@link #dropped} counts. */
  static final int MAX_ENTRIES = 1000;

  /** One distinct error and how often it happened. */
  public record Entry(String source, String area, String message, long count) {
    public Entry {
      Objects.requireNonNull(source);
      Objects.requireNonNull(area);
      Objects.requireNonNull(message);
    }
  }

  private record Key(String source, String area, String message) {}

  private static final Map<Key, long[]> entries = new LinkedHashMap<>();
  private static long dropped;
  private static volatile Supplier<String> nativeSource;
  /** Native entries already counted by a {@link #clear}, subtracted from the native counts. */
  private static final Map<Key, Long> nativeCleared = new LinkedHashMap<>();
  /** Native code's dropped count now, and as it was at the last {@link #clear}. */
  private static long nativeDropped;

  private static long nativeDroppedCleared;

  private ErrorReport() {}

  /** Something the simulator refused, or failed to do, for the app. */
  public static void simulator(String area, String message) {
    add(SIMULATOR, area, message);
  }

  /** A host the app could not resolve or reach. */
  public static void network(String area, String message) {
    add(NETWORK, area, message);
  }

  /** One of the app's own errors. Not printed: the app's log already has it. */
  public static void app(String area, String message) {
    add(APP, area, message);
  }

  static void add(String source, String area, String message) {
    Key key = new Key(source, String.valueOf(area).strip(), String.valueOf(message).strip());
    boolean first;
    synchronized (entries) {
      long[] count = entries.get(key);
      first = count == null;
      if (count != null) {
        count[0]++;
      } else if (entries.size() < MAX_ENTRIES) {
        entries.put(key, new long[] {1});
      } else {
        dropped++;
        return;
      }
    }
    if (first && !APP.equals(source)) {
      System.err.println("android-simulator: " + key.area() + ": " + key.message());
    }
  }

  /**
   * Where native code's entries are read: libbionicloader.so's text, one entry a line as {@code
   * source\tarea\tcount\tmessage}, and {@code dropped\t<n>} when it had too many.
   */
  public static void nativeSource(Supplier<String> source) {
    nativeSource = source;
  }

  /** Every entry: the simulator's, the network's, then the app's; each in first-seen order. */
  public static List<Entry> entries() {
    List<Entry> all = new ArrayList<>();
    synchronized (entries) {
      for (Map.Entry<Key, long[]> e : entries.entrySet()) {
        Key k = e.getKey();
        all.add(new Entry(k.source(), k.area(), k.message(), e.getValue()[0]));
      }
      for (Entry e : nativeEntries()) {
        long seen = nativeCleared.getOrDefault(new Key(e.source(), e.area(), e.message()), 0L);
        if (e.count() > seen) all.add(new Entry(e.source(), e.area(), e.message(), e.count() - seen));
      }
    }
    List<Entry> sorted = new ArrayList<>();
    for (String source : List.of(SIMULATOR, NETWORK, APP)) {
      for (Entry e : all) if (e.source().equals(source)) sorted.add(e);
    }
    for (Entry e : all) if (!List.of(SIMULATOR, NETWORK, APP).contains(e.source())) sorted.add(e);
    return sorted;
  }

  /** Distinct errors that were not kept, past the cap; native code's included. */
  public static long dropped() {
    synchronized (entries) {
      nativeEntries(); // brings nativeDropped up to date
      return dropped + nativeDropped;
    }
  }

  /** Starts the report again: what happened so far no longer counts. */
  public static void clear() {
    synchronized (entries) {
      entries.clear();
      dropped = 0;
      nativeCleared.clear();
      for (Entry e : nativeEntries()) {
        nativeCleared.put(new Key(e.source(), e.area(), e.message()), e.count());
      }
      nativeDroppedCleared += nativeDropped;
      nativeDropped = 0;
    }
  }

  /** Native code's entries, as it counts them (since the process started). Holding the lock. */
  private static List<Entry> nativeEntries() {
    List<Entry> parsed = new ArrayList<>();
    Supplier<String> source = nativeSource;
    if (source == null) return parsed;
    String text;
    try {
      text = source.get();
    } catch (RuntimeException | LinkageError e) {
      return parsed;
    }
    if (text == null) return parsed;
    for (String line : text.split("\n")) {
      String[] fields = line.split("\t", 4);
      if (fields.length == 2 && fields[0].equals("dropped")) {
        nativeDropped = Math.max(0, parseLong(fields[1]) - nativeDroppedCleared);
      } else if (fields.length == 4) {
        parsed.add(new Entry(fields[0], fields[1], fields[3], parseLong(fields[2])));
      }
    }
    return parsed;
  }

  private static long parseLong(String text) {
    try {
      return Long.parseLong(text.trim());
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /**
   * The report as lines for a person: a heading with the counts per source, then one line per
   * entry (at most [max]), as {@code [source] area: message (×count)}. Empty when nothing failed.
   */
  public static List<String> summary(List<Entry> entries, long dropped, int max) {
    List<String> lines = new ArrayList<>();
    if (entries.isEmpty() && dropped == 0) return lines;
    Map<String, Integer> perSource = new LinkedHashMap<>();
    for (Entry e : entries) perSource.merge(e.source(), 1, Integer::sum);
    StringBuilder heading = new StringBuilder("android-simulator: errors this run:");
    String separator = " ";
    for (Map.Entry<String, Integer> s : perSource.entrySet()) {
      heading.append(separator).append(s.getValue()).append(' ').append(s.getKey());
      separator = ", ";
    }
    if (dropped > 0) heading.append(separator).append(dropped).append(" more not kept");
    lines.add(heading.toString());
    int shown = 0;
    for (Entry e : entries) {
      if (shown++ == max) {
        lines.add("  … " + (entries.size() - max) + " more (the errors command lists all)");
        break;
      }
      lines.add(
          "  ["
              + e.source()
              + "] "
              + e.area()
              + ": "
              + e.message()
              + (e.count() > 1 ? " (×" + e.count() + ")" : ""));
    }
    return lines;
  }
}
