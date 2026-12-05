package ee.schimke.composeai.simulator;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The simulated wall clock as an app's {@code System.currentTimeMillis()}, {@code java.time.*.now}
 * / {@code Clock.system*()}, {@code Calendar.getInstance()} and the Android framework's {@code
 * WallTimeInterceptor} see it.
 *
 * <p>{@link ApkClassConverter} rewrites wall-clock calls in converted APK code to this class, and
 * {@code WallTimeInterceptor} routes instrumented framework {@code System.currentTimeMillis()}
 * calls here too, so app code, WorkManager, and the framework all follow {@link DeviceClock}
 * together. Host TLS/network code in the JDK is untouched and stays on host real time.
 */
public final class SimulatorClock {
  private SimulatorClock() {}

  /** A time to read in place of the simulated clock's, for one face's pinned time; or null. */
  private static volatile Long override;

  private static volatile java.util.function.LongSupplier fallbackClock;

  private static final Clock SIM_UTC_CLOCK = new SimClock(ZoneOffset.UTC);

  static void setOverride(Long timeMillis) {
    override = timeMillis;
  }

  public static void setFallbackClock(java.util.function.LongSupplier clock) {
    fallbackClock = clock;
  }

  static Long override() {
    return override;
  }

  /** The current time in epoch milliseconds: the override, else the simulated clock. */
  public static long nowMillis() {
    Long pinned = override;
    if (pinned != null) return pinned.longValue();
    java.util.function.LongSupplier fallback = fallbackClock;
    return fallback != null ? fallback.getAsLong() : System.currentTimeMillis();
  }

  /** Replacement for {@code Instant.now()} in converted APK code. */
  public static Instant instantNow() {
    return Instant.ofEpochMilli(nowMillis());
  }

  /** Replacement for {@code ZonedDateTime.now()} in converted APK code. */
  public static ZonedDateTime zonedNow() {
    return ZonedDateTime.ofInstant(instantNow(), ZoneId.systemDefault());
  }

  /** Replacement for {@code ZonedDateTime.now(ZoneId)} in converted APK code. */
  public static ZonedDateTime zonedNow(ZoneId zone) {
    return ZonedDateTime.ofInstant(instantNow(), zone);
  }

  /** Replacement for {@code LocalDateTime.now()} in converted APK code. */
  public static LocalDateTime localDateTimeNow() {
    return LocalDateTime.ofInstant(instantNow(), ZoneId.systemDefault());
  }

  /** Replacement for {@code LocalDateTime.now(ZoneId)} in converted APK code. */
  public static LocalDateTime localDateTimeNow(ZoneId zone) {
    return LocalDateTime.ofInstant(instantNow(), zone);
  }

  /** Replacement for {@code LocalDate.now()} in converted APK code. */
  public static LocalDate localDateNow() {
    return LocalDate.ofInstant(instantNow(), ZoneId.systemDefault());
  }

  /** Replacement for {@code LocalDate.now(ZoneId)} in converted APK code. */
  public static LocalDate localDateNow(ZoneId zone) {
    return LocalDate.ofInstant(instantNow(), zone);
  }

  /** Replacement for {@code LocalTime.now()} in converted APK code. */
  public static LocalTime localTimeNow() {
    return LocalTime.ofInstant(instantNow(), ZoneId.systemDefault());
  }

  /** Replacement for {@code LocalTime.now(ZoneId)} in converted APK code. */
  public static LocalTime localTimeNow(ZoneId zone) {
    return LocalTime.ofInstant(instantNow(), zone);
  }

  /** Replacement for {@code OffsetDateTime.now()} in converted APK code. */
  public static OffsetDateTime offsetDateTimeNow() {
    return OffsetDateTime.ofInstant(instantNow(), ZoneId.systemDefault());
  }

  /** Replacement for {@code OffsetDateTime.now(ZoneId)} in converted APK code. */
  public static OffsetDateTime offsetDateTimeNow(ZoneId zone) {
    return OffsetDateTime.ofInstant(instantNow(), zone);
  }

  /** Replacement for {@code Clock.systemUTC()} in converted APK code. */
  public static Clock systemUTC() {
    return SIM_UTC_CLOCK;
  }

  /** Replacement for {@code Clock.systemDefaultZone()} in converted APK code. */
  public static Clock systemDefaultZone() {
    return new SimClock(ZoneId.systemDefault());
  }

  /** Replacement for {@code Clock.system(ZoneId)} in converted APK code. */
  public static Clock system(ZoneId zone) {
    return new SimClock(zone);
  }

  /** Replacement for {@code Calendar.getInstance()} in converted APK code. */
  public static Calendar calendarNow() {
    Calendar cal = Calendar.getInstance();
    cal.setTimeInMillis(nowMillis());
    return cal;
  }

  /** Replacement for {@code Calendar.getInstance(TimeZone)} in converted APK code. */
  public static Calendar calendarNow(TimeZone zone) {
    Calendar cal = Calendar.getInstance(zone);
    cal.setTimeInMillis(nowMillis());
    return cal;
  }

  /** Replacement for {@code Calendar.getInstance(Locale)} in converted APK code. */
  public static Calendar calendarNow(Locale locale) {
    Calendar cal = Calendar.getInstance(locale);
    cal.setTimeInMillis(nowMillis());
    return cal;
  }

  /** Replacement for {@code Calendar.getInstance(TimeZone, Locale)} in converted APK code. */
  public static Calendar calendarNow(TimeZone zone, Locale locale) {
    Calendar cal = Calendar.getInstance(zone, locale);
    cal.setTimeInMillis(nowMillis());
    return cal;
  }

  private static final class SimClock extends Clock {
    private final ZoneId zone;

    SimClock(ZoneId zone) {
      this.zone = java.util.Objects.requireNonNull(zone, "zone");
    }

    @Override
    public ZoneId getZone() {
      return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return zone.equals(this.zone) ? this : new SimClock(zone);
    }

    @Override
    public long millis() {
      return nowMillis();
    }

    @Override
    public Instant instant() {
      return instantNow();
    }

    @Override
    public boolean equals(Object obj) {
      return obj instanceof SimClock && zone.equals(((SimClock) obj).zone);
    }

    @Override
    public int hashCode() {
      return zone.hashCode() ^ 0x51a7c10c;
    }
  }

  /**
   * Whether the face must be told the simulated time changed from [last] (null: never told) to
   * [now]. An explicit pin that changed always refreshes, however little it moved (two pins under a
   * second apart can straddle a second or minute boundary); a running simulated clock only once it
   * has moved a second.
   */
  static boolean needsRefresh(Long last, long now, boolean explicitPin) {
    if (last == null) return true;
    return explicitPin ? last.longValue() != now : Math.abs(last.longValue() - now) >= 1000;
  }
}
