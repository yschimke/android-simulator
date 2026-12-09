package ee.schimke.composeai.simulator;

/**
 * {@code java.text.SimpleDateFormat} patterns as the app's own code writes them: the pattern
 * letters ART's core library accepts and the JDK's rejects are written as the JDK's equivalent.
 *
 * <p>Android's {@code SimpleDateFormat} accepts {@code c}, the stand-alone day of the week; the
 * JDK's throws {@code IllegalArgumentException: Illegal pattern character 'c'}. Core library
 * desugaring builds {@code java.time}'s day names from {@code new SimpleDateFormat("cccc")} and
 * {@code "ccc"}, so any app with {@code minSdk} below 26 that asks a {@code DayOfWeek} for its
 * display name crashed (JetLagged's sleep graph, on its first frame). The JDK has no stand-alone
 * forms; {@code E}, the day of the week in context, names the day the same way in English and in
 * most locales. {@code L}, the stand-alone month, needs nothing: the JDK has had it since 8.
 *
 * <p>{@link ApkClassConverter} rewrites the APK's {@code SimpleDateFormat} constructors and {@code
 * applyPattern} calls to pass their pattern through {@link #pattern} first.
 */
public final class AppDateFormats {

  private AppDateFormats() {}

  /** [pattern] with each ART-only letter outside quoted text replaced by the JDK's equivalent. */
  public static String pattern(String pattern) {
    if (pattern == null || pattern.indexOf('c') < 0) return pattern;
    StringBuilder out = new StringBuilder(pattern.length());
    boolean quoted = false;
    for (int i = 0; i < pattern.length(); i++) {
      char ch = pattern.charAt(i);
      if (ch == '\'') {
        // A doubled quote, a literal one, toggles twice and so changes nothing.
        quoted = !quoted;
      } else if (ch == 'c' && !quoted) {
        ch = 'E';
      }
      out.append(ch);
    }
    return out.toString();
  }
}
