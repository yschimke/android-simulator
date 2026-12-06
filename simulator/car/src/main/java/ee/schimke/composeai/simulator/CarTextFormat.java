package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure-JVM formatting and constraint helpers for the Car App Library host: expands {@code
 * DistanceSpan} and {@code DurationSpan} placeholders in {@code CarText} objects reflectively and
 * provides default {@code ConstraintManager} content limits.
 */
final class CarTextFormat {

  static final int PLACE_LIST_LIMIT = 6;

  private CarTextFormat() {}

  /** Standard {@code ConstraintManager} content limits (matching Android Auto / AAOS defaults). */
  static int contentLimit(int type) {
    switch (type) {
      case 0: // CONTENT_LIMIT_TYPE_LIST
      case 1: // CONTENT_LIMIT_TYPE_GRID
      case 2: // CONTENT_LIMIT_TYPE_PLACE_LIST
        return PLACE_LIST_LIMIT;
      case 3: // CONTENT_LIMIT_TYPE_ROUTE_LIST
        return 3;
      case 4: // CONTENT_LIMIT_TYPE_PANE
        return 4;
      default:
        return PLACE_LIST_LIMIT;
    }
  }

  /**
   * Formats a {@code CarText} (or {@code CharSequence}), expanding {@code DistanceSpan} and {@code
   * DurationSpan} placeholders so rows show e.g. {@code "2.5 km · Hall A"} instead of blank space.
   */
  static String carText(Object carText) {
    if (carText == null) return null;
    String raw = carText instanceof CharSequence ? carText.toString() : String.valueOf(carText);
    if (raw.isEmpty()) return null;
    List<Object> spans = list(get(carText, "getSpans"));
    if (spans.isEmpty()) return raw;
    List<SpanReplacement> replacements = new ArrayList<>();
    for (Object wrapper : spans) {
      Object span = get(wrapper, "getCarSpan");
      Object startObj = get(wrapper, "getStart");
      Object endObj = get(wrapper, "getEnd");
      if (span == null || !(startObj instanceof Integer) || !(endObj instanceof Integer)) continue;
      int start = (Integer) startObj;
      int end = (Integer) endObj;
      if (start < 0 || end < start || end > raw.length()) continue;
      String spanKind = span.getClass().getSimpleName();
      String text = null;
      if ("DistanceSpan".equals(spanKind)) {
        text = formatDistance(get(span, "getDistance"));
      } else if ("DurationSpan".equals(spanKind)) {
        Object secs = get(span, "getDurationSeconds");
        if (secs instanceof Long) text = formatDuration((Long) secs);
      }
      if (text != null) replacements.add(new SpanReplacement(start, end, text));
    }
    if (replacements.isEmpty()) return raw;
    replacements.sort(Comparator.comparingInt((SpanReplacement r) -> r.start).reversed());
    StringBuilder out = new StringBuilder(raw);
    for (SpanReplacement r : replacements) {
      out.replace(r.start, r.end, r.replacement);
    }
    return out.toString();
  }

  /** Formats an {@code androidx.car.app.model.Distance} object (reflectively). */
  static String formatDistance(Object distance) {
    if (distance == null) return null;
    Object valObj = get(distance, "getDisplayDistance");
    Object unitObj = get(distance, "getDisplayUnit");
    if (!(valObj instanceof Double) || !(unitObj instanceof Integer)) return null;
    return formatDistance((Double) valObj, (Integer) unitObj);
  }

  /** Formats a Car App Library distance value and {@code Distance.UNIT_*} code. */
  static String formatDistance(double value, int unit) {
    switch (unit) {
      case 1: // UNIT_METERS
        return String.format(Locale.ROOT, "%.0f m", value);
      case 2: // UNIT_KILOMETERS
        return formatCompactNumber(value) + " km";
      case 3: // UNIT_KILOMETERS_P1
        return String.format(Locale.ROOT, "%.1f km", value);
      case 4: // UNIT_MILES
        return formatCompactNumber(value) + " mi";
      case 5: // UNIT_MILES_P1
        return String.format(Locale.ROOT, "%.1f mi", value);
      case 6: // UNIT_FEET
        return String.format(Locale.ROOT, "%.0f ft", value);
      case 7: // UNIT_YARDS
        return String.format(Locale.ROOT, "%.0f yd", value);
      default:
        return formatCompactNumber(value);
    }
  }

  private static String formatCompactNumber(double value) {
    return value == Math.rint(value)
        ? String.format(Locale.ROOT, "%.0f", value)
        : String.format(Locale.ROOT, "%.1f", value);
  }

  /** Formats a duration in seconds for {@code DurationSpan} / {@code TravelEstimate}. */
  static String formatDuration(long seconds) {
    if (seconds < 0) return null;
    long minutes = Math.max(1, Math.round(seconds / 60.0));
    long hours = minutes / 60;
    long rem = minutes % 60;
    if (hours > 0) {
      return rem > 0 ? hours + " hr " + rem + " min" : hours + " hr";
    }
    return minutes + " min";
  }

  private static Object get(Object target, String getter) {
    if (target == null) return null;
    try {
      return target.getClass().getMethod(getter).invoke(target);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  private static List<Object> list(Object value) {
    List<Object> out = new ArrayList<>();
    if (value instanceof Iterable<?>) for (Object o : (Iterable<?>) value) out.add(o);
    return out;
  }

  private static final class SpanReplacement {
    final int start;
    final int end;
    final String replacement;

    SpanReplacement(int start, int end, String replacement) {
      this.start = start;
      this.end = end;
      this.replacement = replacement;
    }
  }
}
