package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.job.JobInfo;
import android.content.Intent;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * Single device-wide clock shared across every form factor (phone, tablet, Wear, TV, car, XR).
 *
 * <p>Owns the simulated wall clock ({@link SimulatorClock#nowMillis()}, {@link
 * SimulatorHooks#currentTimeMillis()}), time zone, 12/24-hour preference, {@code AUTO_TIME}
 * setting, and fast-forward stepping ({@code clock advance}). Fast-forwarding moves both the wall
 * clock and Robolectric's monotonic clock ({@code SystemClock.elapsedRealtime()} / {@code
 * uptimeMillis()} and the main {@code Looper}) together, stepping chronologically through due
 * alarms, {@code JobScheduler} jobs, WorkManager periodic work, Doze maintenance windows, DST
 * transitions, and plugin timers.
 */
public final class DeviceClock {

  /** Bridge from {@code :simulator-core} to {@code SimulatorPluginHost} in {@code :simulator-host}. */
  public interface PluginTimerBridge {
    long nextTimerInMs(long wallNowMs, long elapsedNowMs);

    void onCycle();
  }

  private static final int MAX_ADVANCE_STEPS = 10_000;
  private static final long WORK_SETTLE_TIMEOUT_MS = 2_000L;
  private static final Pattern SHORT_DURATION =
      Pattern.compile("^(\\d+(?:\\.\\d+)?)\\s*(ms|s|m|h|d|w)$", Pattern.CASE_INSENSITIVE);

  private static volatile DeviceClock active;

  private final Application app;
  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
  private final List<PluginTimerBridge> timers = new CopyOnWriteArrayList<>();

  private Navigator navigator;
  private BackgroundWork background;
  private PluginTimerBridge plugins;

  private Long baseWallMillis;
  private long baseUptimeMillis;
  private double rate = 1.0;
  private boolean frozen;
  private Boolean is24HourOverride;
  private boolean autoTime = true;

  public DeviceClock(Application app) {
    this.app = app;
    active = this;
    SimulatorClock.setFallbackClock(DeviceClock::currentTimeMillis);
    try {
      SimulatorHooks.setClockSource(DeviceClock::currentTimeMillis);
    } catch (LinkageError ignored) {
      // Plain JVM unit tests without android.jar.
    }
  }

  /**
   * Installs the device clock before {@code Application.onCreate()} and applies any {@code clock}
   * section from {@code --state}, so app startup code sees the configured date immediately.
   */
  public static DeviceClock installEarly(Application app) {
    DeviceClock clock = new DeviceClock(app);
    List<JSONObject> entries = LaunchState.take("clock");
    for (JSONObject entry : entries) {
      try {
        clock.command(entry);
      } catch (JSONException e) {
        throw new IllegalArgumentException("state section 'clock': " + e.getMessage(), e);
      }
    }
    return clock;
  }

  public static DeviceClock current() {
    return active;
  }

  public static DeviceClock ensure(Application app) {
    DeviceClock existing = active;
    if (existing != null) return existing;
    return new DeviceClock(app);
  }

  public static void resetCurrent() {
    active = null;
    SimulatorClock.setFallbackClock(null);
    try {
      SimulatorHooks.setClockSource(null);
    } catch (LinkageError ignored) {
      // Plain JVM unit tests.
    }
  }

  public static long currentTimeMillis() {
    DeviceClock clock = active;
    return clock != null ? clock.nowMillis() : System.currentTimeMillis();
  }

  /** Wires session-scoped collaborators once {@code Session} starts. */
  public void attachSession(
      Navigator navigator, BackgroundWork background, PluginTimerBridge plugins) {
    this.navigator = navigator;
    this.background = background;
    this.plugins = plugins;
  }

  /**
   * A timer of the simulator's own (a location route's next fix) that {@code clock advance} steps
   * to, so it fires at its time rather than once at the end of the jump.
   */
  public void addTimer(PluginTimerBridge timer) {
    if (timer != null && !timers.contains(timer)) timers.add(timer);
  }

  public void removeTimer(PluginTimerBridge timer) {
    timers.remove(timer);
  }

  public void onChange(Runnable listener) {
    if (listener != null && !listeners.contains(listener)) {
      listeners.add(listener);
    }
  }

  public void removeListener(Runnable listener) {
    listeners.remove(listener);
  }

  private void notifyChanged() {
    for (Runnable listener : new ArrayList<>(listeners)) {
      listener.run();
    }
  }

  public long nowMillis() {
    if (baseWallMillis == null) {
      return System.currentTimeMillis();
    }
    if (frozen || rate == 0.0) {
      return baseWallMillis.longValue();
    }
    long elapsedUptime = Math.max(0L, safeUptimeMillis() - baseUptimeMillis);
    return baseWallMillis.longValue() + Math.round(elapsedUptime * rate);
  }

  public boolean isPinnedOrScaled() {
    return baseWallMillis != null;
  }

  public boolean isFrozen() {
    return baseWallMillis != null && (frozen || rate == 0.0);
  }

  public double rate() {
    return rate;
  }

  public boolean isAutoTime() {
    return autoTime;
  }

  public void pinTimeMillis(Long timeMillis) {
    if (timeMillis == null) {
      baseWallMillis = null;
      frozen = false;
      rate = 1.0;
    } else {
      baseWallMillis = timeMillis;
      baseUptimeMillis = safeUptimeMillis();
      frozen = true;
    }
  }

  public TimeZone timeZone() {
    return TimeZone.getDefault();
  }

  public ZoneId zoneId() {
    return timeZone().toZoneId();
  }

  public boolean isDst() {
    return timeZone().inDaylightTime(new Date(nowMillis()));
  }

  public boolean is24Hour() {
    if (is24HourOverride != null) return is24HourOverride.booleanValue();
    if (app == null) return true;
    String setting =
        Settings.System.getString(app.getContentResolver(), Settings.System.TIME_12_24);
    return setting == null || !"12".equals(setting);
  }

  /**
   * What makes this clock read what it does: a value that changes only when a command, an advance
   * or {@link #follow} changes the clock, not as it ticks. Equal definitions read equal times.
   */
  String definition() {
    return baseWallMillis
        + "@"
        + baseUptimeMillis
        + " x"
        + rate
        + (frozen ? " frozen " : " ")
        + timeZone().getID()
        + " "
        + is24HourOverride
        + " "
        + autoTime;
  }

  /**
   * The wall clock as the device's world keeps it ({@code sim-sysui/1}'s {@code clock} part).
   * Each app's simulator keeps its own clock on its own uptime, which another JVM does not share;
   * the host's wall clock it does. So a set clock is {@code wallMillis} at the host's {@code at},
   * running at {@code rate} from there unless {@code frozen}; {@code wallMillis} null is the host's
   * own time.
   */
  JSONObject part() {
    Protocol.Json part = new Protocol.Json();
    if (baseWallMillis == null) {
      part.put("wallMillis", null);
    } else {
      part.put("wallMillis", nowMillis()).put("at", System.currentTimeMillis());
    }
    return part.put("rate", rate)
        .put("frozen", frozen)
        .put("timeZone", timeZone().getID())
        .put("is24Hour", is24HourOverride)
        .put("autoTime", autoTime)
        .object();
  }

  /**
   * Makes this clock the device's [part] ({@link #part}). A time zone or hour format that changes
   * is broadcast as the {@code clock} command broadcasts it; so is a jump of the wall clock (by more
   * than a second from where this clock was), as {@code ACTION_TIME_CHANGED}. Another app's
   * {@code clock advance} moves this clock without running this app's alarms through the time
   * between: they are due, and fire, on its next cycle.
   */
  void follow(JSONObject part) {
    try {
      long before = nowMillis();
      String zoneBefore = timeZone().getID();
      Boolean hourBefore = is24HourOverride;
      if (part.isNull("wallMillis")) {
        baseWallMillis = null;
        frozen = false;
        rate = 1.0;
      } else {
        rate = part.getDouble("rate");
        frozen = part.getBoolean("frozen");
        long wall = part.getLong("wallMillis");
        if (!frozen) wall += Math.round((System.currentTimeMillis() - part.getLong("at")) * rate);
        baseWallMillis = wall;
        baseUptimeMillis = safeUptimeMillis();
      }
      String zone = part.getString("timeZone");
      if (!zone.equals(zoneBefore)) {
        TimeZone changed = parseTimezone(zone);
        TimeZone.setDefault(changed);
        try {
          SimulatorHooks.notifyTimezoneChanged();
        } catch (LinkageError ignored) {
          // Plain JVM unit tests without android.jar.
        }
        if (navigator != null || app != null) {
          DeviceState.broadcastTimezoneChanged(changed, app, navigator);
        }
      }
      is24HourOverride = part.isNull("is24Hour") ? null : part.getBoolean("is24Hour");
      // The bar and the lock screen read DateFormat.is24HourFormat, which reads the setting: an app
      // that joins after the one that set it has gone has only this to go by.
      if (app != null && is24HourOverride != null) {
        Settings.System.putString(
            app.getContentResolver(),
            Settings.System.TIME_12_24,
            is24HourOverride.booleanValue() ? "24" : "12");
      }
      if (part.getBoolean("autoTime") != autoTime) setAutoTimeSetting(part.getBoolean("autoTime"));
      if (navigator != null || app != null) {
        if (!java.util.Objects.equals(hourBefore, is24HourOverride) && is24HourOverride != null) {
          broadcast(
              new Intent(Intent.ACTION_TIME_CHANGED)
                  .putExtra(
                      "android.intent.extra.TIME_PREF_24_HOUR_FORMAT",
                      is24HourOverride.booleanValue() ? 1 : 0));
        } else if (Math.abs(nowMillis() - before) > 1_000L) {
          broadcast(new Intent(Intent.ACTION_TIME_CHANGED));
        }
      }
      notifyChanged();
    } catch (JSONException e) {
      throw new IllegalArgumentException("clock part: " + e.getMessage(), e);
    }
  }

  /** Handles the {@code clock} control-channel command on every form factor. */
  public JSONObject command(JSONObject c) throws JSONException {
    if (c.optBoolean("reset", false)) {
      baseWallMillis = null;
      frozen = false;
      rate = 1.0;
      is24HourOverride = null;
      setAutoTimeSetting(true);
      notifyChanged();
      return describeClock();
    }

    long wallBefore = nowMillis();
    int offsetBefore = timeZone().getOffset(wallBefore);

    TimeZone changedZone = null;
    String zoneArg =
        c.has("timeZone") && !c.isNull("timeZone")
            ? c.getString("timeZone")
            : (c.has("timezone") && !c.isNull("timezone") ? c.getString("timezone") : null);
    if (zoneArg != null) {
      changedZone = parseTimezone(zoneArg);
      TimeZone.setDefault(changedZone);
    }

    Boolean changed24Hour = null;
    if (c.has("is24Hour") && !c.isNull("is24Hour")) {
      boolean v = c.getBoolean("is24Hour");
      is24HourOverride = Boolean.valueOf(v);
      changed24Hour = is24HourOverride;
      if (app != null) {
        Settings.System.putString(
            app.getContentResolver(), Settings.System.TIME_12_24, v ? "24" : "12");
      }
    }

    if (c.has("autoTime") && !c.isNull("autoTime")) {
      setAutoTimeSetting(c.getBoolean("autoTime"));
    }

    boolean hasFreezeArg =
        (c.has("frozen") && !c.isNull("frozen")) || (c.has("freeze") && !c.isNull("freeze"));
    boolean freezeArgValue =
        c.has("frozen") && !c.isNull("frozen")
            ? c.getBoolean("frozen")
            : (c.has("freeze") && !c.isNull("freeze") && c.getBoolean("freeze"));

    Long resolvedMillis = null;
    boolean isSetVerb = false;
    if (c.has("set") && !c.isNull("set")) {
      Object raw = c.get("set");
      resolvedMillis =
          raw instanceof Number
              ? Long.valueOf(((Number) raw).longValue())
              : Long.valueOf(parseTimeSpec(String.valueOf(raw), nowMillis(), zoneId()));
      isSetVerb = true;
    } else if (c.has("setMillis") && !c.isNull("setMillis")) {
      resolvedMillis = Long.valueOf(c.getLong("setMillis"));
      isSetVerb = true;
    } else if (c.has("timeMillis")) {
      if (c.isNull("timeMillis")) {
        baseWallMillis = null;
        frozen = false;
      } else {
        resolvedMillis = Long.valueOf(c.getLong("timeMillis"));
      }
    } else if (c.has("time") && !c.isNull("time")) {
      resolvedMillis = Long.valueOf(parseTimeSpec(c.getString("time"), nowMillis(), zoneId()));
    } else if (c.has("iso") && !c.isNull("iso")) {
      resolvedMillis = Long.valueOf(parseTimeSpec(c.getString("iso"), nowMillis(), zoneId()));
    } else if (c.has("hour") || c.has("minute") || c.has("second")) {
      ZonedDateTime cur = Instant.ofEpochMilli(nowMillis()).atZone(zoneId());
      int h = c.optInt("hour", cur.getHour());
      int m = c.optInt("minute", cur.getMinute());
      int s = c.optInt("second", cur.getSecond());
      int ms = c.optInt("millisecond", 0);
      resolvedMillis =
          Long.valueOf(
              cur.withHour(h)
                  .withMinute(m)
                  .withSecond(s)
                  .withNano(ms * 1_000_000)
                  .toInstant()
                  .toEpochMilli());
    }

    boolean wallTimeExplicitlySet = false;
    if (resolvedMillis != null) {
      baseWallMillis = resolvedMillis;
      baseUptimeMillis = safeUptimeMillis();
      wallTimeExplicitlySet = true;
      if (isSetVerb && !c.has("autoTime")) {
        setAutoTimeSetting(false);
      }
      if (!hasFreezeArg && !c.has("rate")) {
        // `set` starts ticking from the given date; Wear's `time`/`timeMillis`/`iso` freezes.
        frozen = !isSetVerb;
      }
    }

    if (c.has("rate") && !c.isNull("rate")) {
      double newRate = c.getDouble("rate");
      if (newRate < 0) throw new IllegalArgumentException("clock rate must be >= 0");
      long current = resolvedMillis != null ? resolvedMillis.longValue() : nowMillis();
      baseWallMillis = Long.valueOf(current);
      baseUptimeMillis = safeUptimeMillis();
      rate = newRate;
      if (!hasFreezeArg) {
        frozen = (newRate == 0.0);
      }
    }

    if (hasFreezeArg) {
      long current = resolvedMillis != null ? resolvedMillis.longValue() : nowMillis();
      baseWallMillis = Long.valueOf(current);
      baseUptimeMillis = safeUptimeMillis();
      frozen = freezeArgValue;
    }

    if (changedZone != null) {
      try {
        SimulatorHooks.notifyTimezoneChanged();
      } catch (LinkageError ignored) {
        // Plain JVM unit tests without android.jar.
      }
      if (navigator != null || app != null) {
        DeviceState.broadcastTimezoneChanged(changedZone, app, navigator);
      }
    }
    if (changed24Hour != null && (navigator != null || app != null)) {
      Intent timeChanged =
          new Intent(Intent.ACTION_TIME_CHANGED)
              .putExtra(
                  "android.intent.extra.TIME_PREF_24_HOUR_FORMAT",
                  changed24Hour.booleanValue() ? 1 : 0);
      broadcast(timeChanged);
    } else if (wallTimeExplicitlySet && (navigator != null || app != null)) {
      broadcast(new Intent(Intent.ACTION_TIME_CHANGED));
      // Crossing a DST boundary on a manual time jump also changes the local UTC offset.
      if (changedZone == null && timeZone().getOffset(nowMillis()) != offsetBefore) {
        DeviceState.broadcastTimezoneChanged(timeZone(), app, navigator);
      }
    }

    AdvanceResult advanceResult = null;
    if ((c.has("advance") && !c.isNull("advance"))
        || (c.has("advanceMs") && !c.isNull("advanceMs"))) {
      long advanceMs;
      if (c.has("advanceMs") && !c.isNull("advanceMs")) {
        advanceMs = c.getLong("advanceMs");
      } else {
        Object raw = c.get("advance");
        advanceMs =
            raw instanceof Number
                ? ((Number) raw).longValue()
                : parseAdvanceMs(String.valueOf(raw), nowMillis(), zoneId());
      }
      if (advanceMs < 0) throw new IllegalArgumentException("clock advance must be >= 0");
      advanceResult = advanceBy(advanceMs);
    }

    notifyChanged();
    JSONObject result = describeClock();
    if (advanceResult != null) {
      result.put("advancedMs", advanceResult.advancedMs);
      result.put("steps", advanceResult.steps);
      result.put("alarmsFired", advanceResult.alarmsFired);
      result.put("jobsStarted", advanceResult.jobsStarted);
      result.put("dstTransitions", advanceResult.dstTransitions);
    }
    return result;
  }

  private static final class AdvanceResult {
    final long advancedMs;
    final int steps;
    final int alarmsFired;
    final int jobsStarted;
    final int dstTransitions;

    AdvanceResult(
        long advancedMs, int steps, int alarmsFired, int jobsStarted, int dstTransitions) {
      this.advancedMs = advancedMs;
      this.steps = steps;
      this.alarmsFired = alarmsFired;
      this.jobsStarted = jobsStarted;
      this.dstTransitions = dstTransitions;
    }
  }

  /**
   * Fast-forwards both wall time and monotonic time ({@code SystemClock.elapsedRealtime()} / {@code
   * uptimeMillis()}) by {@code totalMs}, stepping chronologically through due alarms, jobs,
   * WorkManager periodic work, Doze maintenance windows, DST transitions, and plugin timers.
   */
  private AdvanceResult advanceBy(long totalMs) {
    if (totalMs == 0) {
      return new AdvanceResult(0L, 0, 0, 0, 0);
    }
    long remainingMs = totalMs;
    int steps = 0;
    int alarmsFired = 0;
    int jobsStarted = 0;
    int dstTransitions = 0;

    // Anchor wall clock so stepClockBy preserves exact deltas even from live/unpinned mode.
    if (baseWallMillis == null) {
      baseWallMillis = Long.valueOf(System.currentTimeMillis());
      baseUptimeMillis = safeUptimeMillis();
    }

    Alarms alarms = background != null ? background.alarms() : null;
    Jobs jobs = background != null ? background.jobs() : null;
    PowerIdle powerIdle = background != null ? background.powerIdle() : null;

    while (remainingMs > 0 && steps < MAX_ADVANCE_STEPS) {
      long wallNow = nowMillis();
      long elapsedNow = safeElapsedRealtime();

      long nextStep = remainingMs;
      if (alarms != null) {
        long nextAlarm = alarms.nextDueInMs();
        if (nextAlarm < nextStep) nextStep = nextAlarm;
      }
      if (jobs != null) {
        long nextJob = jobs.nextDueInMs();
        if (nextJob < nextStep) nextStep = nextJob;
      }
      if (powerIdle != null) {
        long nextWindow = powerIdle.nextWindowTransitionInMs(elapsedNow);
        if (nextWindow < nextStep) nextStep = nextWindow;
      }
      if (plugins != null) {
        long nextPlugin = plugins.nextTimerInMs(wallNow, elapsedNow);
        if (nextPlugin < nextStep) nextStep = nextPlugin;
      }
      for (PluginTimerBridge timer : timers) {
        long next = timer.nextTimerInMs(wallNow, elapsedNow);
        if (next < nextStep) nextStep = next;
      }
      long nextDst = nextDstTransitionInMs(wallNow, zoneId());
      if (nextDst < nextStep) nextStep = nextDst;

      // Avoid spinning on a 0-ms step forever: once work at the current instant is drained,
      // ensure we make forward progress or finish.
      long stepMs = Math.max(0L, Math.min(nextStep, remainingMs));
      int offsetBefore = timeZone().getOffset(wallNow);

      if (stepMs > 0) {
        stepClockBy(stepMs);
        remainingMs -= stepMs;
      }
      steps++;

      long wallAfter = nowMillis();
      long elapsedAfter = safeElapsedRealtime();

      if (timeZone().getOffset(wallAfter) != offsetBefore) {
        dstTransitions++;
        if (navigator != null || app != null) {
          DeviceState.broadcastTimezoneChanged(timeZone(), app, navigator);
        }
      }

      if (powerIdle != null) {
        powerIdle.updateMaintenance(elapsedAfter);
      }

      idleMainLooper();

      Map<Integer, JobInfo> dueWm =
          jobs != null ? jobs.dueWorkManagerJobs() : java.util.Collections.emptyMap();

      int stepAlarms = alarms != null ? alarms.cycle() : 0;
      int stepJobs = jobs != null ? jobs.cycle() : 0;
      alarmsFired += stepAlarms;
      jobsStarted += stepJobs;

      if (plugins != null) {
        plugins.onCycle();
      }
      for (PluginTimerBridge timer : timers) timer.onCycle();

      idleMainLooper();

      if (jobs != null && (jobs.hasRunningJobs() || !dueWm.isEmpty())) {
        awaitAsyncWork(jobs, dueWm);
        jobsStarted += jobs.reportCompletedWorkManagerJobs(dueWm);
      }

      // If we took a 0-ms step and nothing fired or changed, advance at least 1 ms so we never
      // stall on a repeating or unrunnable item.
      if (stepMs == 0 && stepAlarms == 0 && stepJobs == 0 && dueWm.isEmpty()) {
        long nudge = Math.min(1L, remainingMs);
        if (nudge > 0) {
          stepClockBy(nudge);
          remainingMs -= nudge;
        } else {
          break;
        }
      }
    }

    if (navigator != null || app != null) {
      broadcast(new Intent(Intent.ACTION_TIME_TICK));
    }
    return new AdvanceResult(totalMs - remainingMs, steps, alarmsFired, jobsStarted, dstTransitions);
  }

  private void stepClockBy(long stepMs) {
    long currentWall = nowMillis();
    advanceMonotonic(stepMs);
    baseWallMillis = Long.valueOf(currentWall + stepMs);
    baseUptimeMillis = safeUptimeMillis();
  }

  private static void advanceMonotonic(long stepMs) {
    if (stepMs <= 0) return;
    try {
      ShadowSystemClock.advanceBy(Duration.ofMillis(stepMs));
    } catch (Throwable ignored) {
      // Plain JVM unit tests without Robolectric sandbox.
    }
  }

  private static void idleMainLooper() {
    try {
      Looper main = Looper.getMainLooper();
      if (main != null) {
        Shadows.shadowOf(main).idle();
      }
    } catch (Throwable ignored) {
      // Plain JVM unit tests without Robolectric sandbox.
    }
  }

  private static void awaitAsyncWork(Jobs jobs, Map<Integer, JobInfo> dueWm) {
    long deadline = System.nanoTime() + WORK_SETTLE_TIMEOUT_MS * 1_000_000L;
    while (System.nanoTime() < deadline) {
      idleMainLooper();
      boolean running = jobs.hasRunningJobs();
      boolean wmPending = jobs.anyStillPendingUnchanged(dueWm);
      if (!running && !wmPending) break;
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    // WorkManager cancels the finished period's JobInfo a few milliseconds before scheduling the
    // next period's JobInfo on its background executor; give it a short window to appear so the
    // next clock advance step sees it rather than skipping past it.
    if (!dueWm.isEmpty() && !jobs.hasNewWorkManagerJob(dueWm)) {
      long rescheduleDeadline = System.nanoTime() + 150_000_000L;
      while (System.nanoTime() < rescheduleDeadline && !jobs.hasNewWorkManagerJob(dueWm)) {
        idleMainLooper();
        try {
          Thread.sleep(5);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
    idleMainLooper();
  }

  static long nextDstTransitionInMs(long wallNowMs, ZoneId zone) {
    ZoneOffsetTransition transition =
        zone.getRules().nextTransition(Instant.ofEpochMilli(wallNowMs));
    if (transition == null) return Long.MAX_VALUE;
    long atMs = transition.getInstant().toEpochMilli();
    if (atMs <= wallNowMs) return Long.MAX_VALUE;
    return atMs - wallNowMs;
  }

  private void setAutoTimeSetting(boolean enabled) {
    autoTime = enabled;
    if (app != null) {
      Settings.Global.putInt(
          app.getContentResolver(), Settings.Global.AUTO_TIME, enabled ? 1 : 0);
    }
  }

  private void broadcast(Intent intent) {
    if (navigator != null) {
      navigator.broadcast(intent);
    } else if (app != null) {
      app.sendBroadcast(intent);
    }
  }

  public JSONObject describeClock() {
    long now = nowMillis();
    ZonedDateTime zdt = Instant.ofEpochMilli(now).atZone(zoneId());
    return new Protocol.Json()
        .put("timeMillis", now)
        .put("iso", zdt.toOffsetDateTime().toString())
        .put("timeZone", timeZone().getID())
        .put("offsetMinutes", timeZone().getOffset(now) / 60_000)
        .put("is24Hour", is24Hour())
        .put("isDst", isDst())
        .put("autoTime", autoTime)
        .put("pinned", baseWallMillis != null)
        .put("frozen", isFrozen())
        .put("rate", rate)
        .put("elapsedRealtimeMs", safeElapsedRealtime())
        .put("uptimeMs", safeUptimeMillis())
        .object();
  }

  public static TimeZone parseTimezone(String id) {
    TimeZone zone = TimeZone.getTimeZone(id);
    if (!zone.getID().equals(id) && !"GMT".equals(id) && !"UTC".equals(id)) {
      throw new IllegalArgumentException("unknown time zone " + id);
    }
    return zone;
  }

  /**
   * Parses an ISO-8601 instant, offset/local date-time, local date, or {@code HH:mm[:ss]} time of
   * day in {@code zone}.
   */
  public static long parseTimeSpec(String raw, long referenceMillis, ZoneId zone) {
    String s = raw.trim();
    try {
      return Instant.parse(s).toEpochMilli();
    } catch (RuntimeException ignored) {
    }
    try {
      return OffsetDateTime.parse(s).toInstant().toEpochMilli();
    } catch (RuntimeException ignored) {
    }
    try {
      return LocalDateTime.parse(s).atZone(zone).toInstant().toEpochMilli();
    } catch (RuntimeException ignored) {
    }
    try {
      return LocalDate.parse(s).atStartOfDay(zone).toInstant().toEpochMilli();
    } catch (RuntimeException ignored) {
    }
    try {
      LocalTime lt = LocalTime.parse(s);
      LocalDate date = Instant.ofEpochMilli(referenceMillis).atZone(zone).toLocalDate();
      return ZonedDateTime.of(date, lt, zone).toInstant().toEpochMilli();
    } catch (RuntimeException ignored) {
    }
    throw new IllegalArgumentException(
        "could not parse time '" + raw + "' (use ISO-8601 instant, date, or HH:mm[:ss])");
  }

  /**
   * Parses a forward duration for {@code clock advance}: ISO-8601 period/duration ({@code P30D},
   * {@code P1W}, {@code P1M}, {@code PT2H30M}, {@code P7DT12H}) or compact shorthand ({@code 30d},
   * {@code 2h}, {@code 15m}, {@code 30s}, {@code 500ms}), evaluated from {@code startWallMillis} in
   * {@code zone}.
   */
  public static long parseAdvanceMs(String raw, long startWallMillis, ZoneId zone) {
    String s = raw.trim();
    if (s.isEmpty()) {
      throw new IllegalArgumentException("clock advance duration must not be empty");
    }
    if (s.startsWith("-")) {
      throw new IllegalArgumentException("clock advance must be >= 0: " + raw);
    }
    Matcher shortMatch = SHORT_DURATION.matcher(s);
    if (shortMatch.matches()) {
      double value = Double.parseDouble(shortMatch.group(1));
      String unit = shortMatch.group(2).toLowerCase(Locale.ROOT);
      double multiplier;
      switch (unit) {
        case "ms":
          multiplier = 1.0;
          break;
        case "s":
          multiplier = 1_000.0;
          break;
        case "m":
          multiplier = 60_000.0;
          break;
        case "h":
          multiplier = 3_600_000.0;
          break;
        case "d":
          multiplier = 86_400_000.0;
          break;
        case "w":
          multiplier = 7 * 86_400_000.0;
          break;
        default:
          throw new IllegalArgumentException("unknown duration unit: " + unit);
      }
      return Math.round(value * multiplier);
    }
    String upper = s.toUpperCase(Locale.ROOT);
    if (upper.startsWith("P")) {
      int tIndex = upper.indexOf('T');
      ZonedDateTime start = Instant.ofEpochMilli(startWallMillis).atZone(zone);
      ZonedDateTime end = start;
      if (tIndex < 0) {
        Period period = Period.parse(upper);
        end = end.plus(period);
      } else {
        if (tIndex > 1) {
          Period period = Period.parse(upper.substring(0, tIndex));
          end = end.plus(period);
        }
        Duration duration = Duration.parse("P" + upper.substring(tIndex));
        end = end.plus(duration);
      }
      long delta = end.toInstant().toEpochMilli() - startWallMillis;
      if (delta < 0) throw new IllegalArgumentException("clock advance must be >= 0: " + raw);
      return delta;
    }
    throw new IllegalArgumentException(
        "could not parse advance duration '"
            + raw
            + "' (use ISO-8601 like P30D, PT2H, P7DT12H or shorthand like 30d, 2h, 500ms)");
  }

  private static long safeUptimeMillis() {
    try {
      return SystemClock.uptimeMillis();
    } catch (Throwable ignored) {
      return System.nanoTime() / 1_000_000L;
    }
  }

  private static long safeElapsedRealtime() {
    try {
      return SystemClock.elapsedRealtime();
    } catch (Throwable ignored) {
      return System.nanoTime() / 1_000_000L;
    }
  }
}
