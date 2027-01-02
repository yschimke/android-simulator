package ee.schimke.composeai.simulator;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlarmManager;

/**
 * The app's {@code AlarmManager} alarms go off. Robolectric records them and never fires one, so
 * a reminder app's alarm, or a sync scheduled with {@code setExactAndAllowWhileIdle}, never runs.
 * Each cycle the alarms due on their own clock ({@code RTC} on the wall clock, {@code ELAPSED} on
 * elapsed realtime, {@link WorkTiming}) fire as the system fires them: a {@code PendingIntent}
 * through {@link PendingIntents} (a broadcast reaches manifest receivers, an activity the back
 * stack), an {@code OnAlarmListener} on its handler or executor; a repeating alarm is set again
 * for its next interval. Each firing is an {@code alarm} event.
 *
 * <p>Exact alarms are allowed when the manifest asks for {@code SCHEDULE_EXACT_ALARM} or {@code
 * USE_EXACT_ALARM}, as on a device that granted them; the {@code alarms} command lists what is
 * set, fires one now ({@code fire}) and grants or revokes exact alarms ({@code exact}), with the
 * broadcast that goes with it.
 */
final class Alarms {

  private final Application app;
  private final Protocol protocol;
  private final Navigator navigator;
  private final AlarmManager alarms;
  private final PowerIdle powerIdle;

  Alarms(Application app, Protocol protocol, Navigator navigator, PowerIdle powerIdle) {
    this.app = app;
    this.protocol = protocol;
    this.navigator = navigator;
    this.alarms = app.getSystemService(AlarmManager.class);
    this.powerIdle = powerIdle;
  }

  /**
   * Before {@code Application.onCreate()}: exact alarms as the manifest's permissions grant.
   * Starting on Android 14 (API 34), newly installed apps targeting API 33+ have {@code
   * SCHEDULE_EXACT_ALARM} denied by default and only {@code USE_EXACT_ALARM} grants exact alarms
   * automatically.
   */
  static void grantExact(Application app) {
    if (Build.VERSION.SDK_INT < 31) return;
    ShadowAlarmManager.setCanScheduleExactAlarms(defaultExactAllowed(app));
  }

  static boolean defaultExactAllowed(
      boolean hasScheduleExact, boolean hasUseExact, int sdk, int targetSdk) {
    if (sdk < 31) return true;
    if (hasUseExact) return true;
    if (!hasScheduleExact) return false;
    return sdk < 34 || targetSdk < 33;
  }

  private static boolean defaultExactAllowed(Application app) {
    try {
      PackageInfo info =
          app.getPackageManager()
              .getPackageInfo(app.getPackageName(), PackageManager.GET_PERMISSIONS);
      if (info.requestedPermissions == null) return false;
      List<String> requested = Arrays.asList(info.requestedPermissions);
      return defaultExactAllowed(
          requested.contains(Manifest.permission.SCHEDULE_EXACT_ALARM),
          requested.contains("android.permission.USE_EXACT_ALARM"),
          Build.VERSION.SDK_INT,
          Permissions.targetSdk(app));
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  /** Every alarm set through any context, soonest first on its own clock. */
  private List<ShadowAlarmManager.ScheduledAlarm> scheduled() {
    long elapsed = SystemClock.elapsedRealtime();
    long wall = SimulatorClock.nowMillis();
    // Robolectric keeps one schedule for every context's AlarmManager, as a device does.
    List<ShadowAlarmManager.ScheduledAlarm> all =
        Shadow.<ShadowAlarmManager>extract(alarms).getScheduledAlarms();
    all.sort(
        java.util.Comparator.comparingLong(
            alarm -> WorkTiming.alarmIn(alarm.type, alarm.triggerAtTime, elapsed, wall)));
    return all;
  }

  /** Milliseconds until the soonest runnable alarm is due, or {@link Long#MAX_VALUE} if none. */
  long nextDueInMs() {
    long elapsed = SystemClock.elapsedRealtime();
    long wall = SimulatorClock.nowMillis();
    long soonest = Long.MAX_VALUE;
    for (ShadowAlarmManager.ScheduledAlarm alarm : scheduled()) {
      long in = WorkTiming.alarmIn(alarm.type, alarm.triggerAtTime, elapsed, wall);
      long baseWait = Math.max(0L, in);
      if (powerIdle != null) {
        long throttle =
            powerIdle.alarmThrottleRemainingMs(
                isAllowWhileIdle(alarm), isAlarmClock(alarm), elapsed);
        if (throttle == Long.MAX_VALUE) {
          // Deferred by Doze until the next maintenance window (which DeviceClock steps to).
          continue;
        }
        baseWait = Math.max(baseWait, throttle);
      }
      if (baseWait < soonest) soonest = baseWait;
    }
    return soonest;
  }

  /** One cycle: fires every alarm now due (and not deferred by Doze/Standby). Returns count fired. */
  int cycle() {
    long elapsed = SystemClock.elapsedRealtime();
    long wall = SimulatorClock.nowMillis();
    int firedCount = 0;
    // Each firing changes the queue; take the soonest due one at a time.
    for (int guard = 0; guard < 100; guard++) {
      ShadowAlarmManager.ScheduledAlarm due = null;
      for (ShadowAlarmManager.ScheduledAlarm alarm : scheduled()) {
        if (!WorkTiming.alarmDue(alarm.type, alarm.triggerAtTime, elapsed, wall)) {
          continue;
        }
        if (powerIdle != null
            && powerIdle.alarmDeferredReason(
                    isAllowWhileIdle(alarm), isAlarmClock(alarm), elapsed)
                != null) {
          continue;
        }
        due = alarm;
        break;
      }
      if (due == null) return firedCount;
      fire(due, "due");
      firedCount++;
    }
    return firedCount;
  }

  /** Takes [alarm] off the schedule (setting a repeating one again) and delivers it. */
  private JSONObject fire(ShadowAlarmManager.ScheduledAlarm alarm, String why) {
    boolean allowWhileIdle = isAllowWhileIdle(alarm);
    JSONObject described = describe(alarm, -1);
    if (alarm.operation != null) {
      alarms.cancel(alarm.operation);
      if (alarm.interval > 0) {
        long next = alarm.triggerAtTime + alarm.interval;
        long now = now(alarm.type);
        if (next <= now) next = now + alarm.interval;
        alarms.setRepeating(alarm.type, next, alarm.interval, alarm.operation);
      }
    } else if (alarm.onAlarmListener != null) {
      alarms.cancel(alarm.onAlarmListener);
    }
    if (powerIdle != null && "due".equals(why)) {
      powerIdle.recordAlarmFired(allowWhileIdle, SystemClock.elapsedRealtime());
    }
    Protocol.Json event = new Protocol.Json().put("why", why).put("alarm", described);
    try {
      if (alarm.operation != null) {
        org.robolectric.shadows.ShadowPendingIntent pending = Shadow.extract(alarm.operation);
        if (pending.isForegroundService() && pending.getSavedIntent() != null) {
          // As getForegroundService's delivery does: the service has its deadline to call
          // startForeground.
          Navigator.expectForeground(pending.getSavedIntent());
        }
        event.put("result", PendingIntents.send(alarm.operation, null, navigator));
      } else if (alarm.onAlarmListener != null) {
        AlarmManager.OnAlarmListener listener = alarm.onAlarmListener;
        if (alarm.executor != null) {
          alarm.executor.execute(listener::onAlarm);
        } else {
          Handler handler =
              alarm.handler != null ? alarm.handler : new Handler(Looper.getMainLooper());
          handler.post(listener::onAlarm);
        }
      }
    } catch (RuntimeException e) {
      event.put("error", String.valueOf(e));
    }
    JSONObject fired = event.object();
    protocol.event("alarm", fired);
    return fired;
  }

  private static long now(int type) {
    return type == WorkTiming.RTC || type == WorkTiming.RTC_WAKEUP
        ? SimulatorClock.nowMillis()
        : SystemClock.elapsedRealtime();
  }

  private static boolean isAllowWhileIdle(ShadowAlarmManager.ScheduledAlarm alarm) {
    return alarm.allowWhileIdle;
  }

  private static boolean isAlarmClock(ShadowAlarmManager.ScheduledAlarm alarm) {
    return alarm.showIntent != null;
  }

  /** The {@code alarms} command. */
  JSONObject command(JSONObject c) throws JSONException {
    if (c.has("exact")) setExact(c.getBoolean("exact"));
    if (c.has("fire")) {
      List<ShadowAlarmManager.ScheduledAlarm> all = scheduled();
      Object which = c.get("fire");
      int index = "next".equals(which) ? 0 : c.getInt("fire");
      if (index < 0 || index >= all.size()) {
        throw new IllegalArgumentException(
            all.isEmpty() ? "no alarm is set" : "no alarm " + which + " (" + all.size() + " set)");
      }
      return fire(all.get(index), "command");
    }
    JSONArray list = new JSONArray();
    List<ShadowAlarmManager.ScheduledAlarm> all = scheduled();
    for (int i = 0; i < all.size(); i++) list.put(describe(all.get(i), i));
    return new Protocol.Json()
        .put("alarms", list)
        .put("canScheduleExactAlarms", Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms())
        .object();
  }

  /** The {@code exact} grant, as Settings' "Alarms & reminders" switch sets it ({@link AppSettings}). */
  private void setExact(boolean exact) {
    if (Build.VERSION.SDK_INT < 31) return;
    new AppSettings(app, protocol, navigator::broadcast).set(AppSettings.Setting.EXACT_ALARMS, exact);
  }

  private JSONObject describe(ShadowAlarmManager.ScheduledAlarm alarm, int index) {
    long elapsed = SystemClock.elapsedRealtime();
    long in = WorkTiming.alarmIn(alarm.type, alarm.triggerAtTime, elapsed, SimulatorClock.nowMillis());
    String deferredFor =
        powerIdle == null
            ? null
            : powerIdle.alarmDeferredReason(isAllowWhileIdle(alarm), isAlarmClock(alarm), elapsed);
    Protocol.Json json =
        new Protocol.Json()
            .put("index", index < 0 ? null : index)
            .put("type", typeName(alarm.type))
            .put("triggerAtMs", alarm.triggerAtTime)
            .put("inMs", in)
            .put("intervalMs", alarm.interval > 0 ? alarm.interval : null)
            .put("allowWhileIdle", isAllowWhileIdle(alarm) ? true : null)
            .put("deferredFor", deferredFor)
            .put("tag", alarm.getTag());
    PendingIntent operation = alarm.operation;
    if (operation != null) {
      Intent intent = Shadow.<org.robolectric.shadows.ShadowPendingIntent>extract(operation)
          .getSavedIntent();
      json.put("intent", intent == null ? null : Intents.toJson(intent));
    } else {
      json.put("listener", alarm.onAlarmListener == null ? null : alarm.onAlarmListener.getClass().getName());
    }
    return json.object();
  }

  private static String typeName(int type) {
    switch (type) {
      case AlarmManager.RTC_WAKEUP:
        return "RTC_WAKEUP";
      case AlarmManager.RTC:
        return "RTC";
      case AlarmManager.ELAPSED_REALTIME_WAKEUP:
        return "ELAPSED_REALTIME_WAKEUP";
      case AlarmManager.ELAPSED_REALTIME:
        return "ELAPSED_REALTIME";
      default:
        return String.valueOf(type);
    }
  }
}
