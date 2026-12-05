package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.usage.UsageStatsManager;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.shadows.ShadowUsageStatsManager;

/**
 * Device Doze ({@code idle}) and App Standby bucket ({@code standby}) state.
 *
 * <p>When Doze is active and the app is not ignoring battery optimizations, non-whitelisted alarms
 * and jobs defer until a Doze maintenance window (1h, 2h, 4h, then every 6h for 5 minutes each),
 * {@code set*AndAllowWhileIdle} alarms are throttled to once per 9 minutes, and app network access
 * is blocked outside maintenance windows. App Standby buckets throttle jobs and alarms to the
 * bucket's cadence ({@link WorkTiming}).
 */
final class PowerIdle {

  private final Application app;
  private final Protocol protocol;
  private final Navigator navigator;

  private boolean doze;
  private boolean inMaintenance;
  private boolean whitelisted;
  private int standbyBucket = WorkTiming.STANDBY_ACTIVE;

  private int windowIndex;
  private int windowsCompleted;
  private long nextWindowStartElapsedMs = -1L;
  private long maintenanceEndElapsedMs = -1L;

  private long lastAllowWhileIdleAlarmElapsedMs = -1L;
  private long lastStandbyAlarmElapsedMs = -1L;
  private long lastStandbyJobElapsedMs = -1L;

  PowerIdle(Application app, Protocol protocol, Navigator navigator) {
    this.app = app;
    this.protocol = protocol;
    this.navigator = navigator;
  }

  /** True when Doze is actively restricting this app (in Doze, not whitelisted, not in maintenance). */
  boolean isDozeRestricted() {
    return doze && !whitelisted && !inMaintenance;
  }

  boolean isDoze() {
    return doze;
  }

  boolean isInMaintenance() {
    return inMaintenance;
  }

  boolean isWhitelisted() {
    return whitelisted;
  }

  int standbyBucket() {
    return standbyBucket;
  }

  String alarmDeferredReason(boolean allowWhileIdle, boolean alarmClock, long elapsedNow) {
    return WorkTiming.alarmDeferredReason(
        isDozeRestricted(),
        allowWhileIdle,
        alarmClock,
        elapsedNow,
        lastAllowWhileIdleAlarmElapsedMs,
        standbyBucket,
        lastStandbyAlarmElapsedMs);
  }

  long alarmThrottleRemainingMs(boolean allowWhileIdle, boolean alarmClock, long elapsedNow) {
    return WorkTiming.alarmThrottleRemainingMs(
        isDozeRestricted(),
        allowWhileIdle,
        alarmClock,
        elapsedNow,
        lastAllowWhileIdleAlarmElapsedMs,
        standbyBucket,
        lastStandbyAlarmElapsedMs);
  }

  void recordAlarmFired(boolean allowWhileIdle, long elapsedNow) {
    if (allowWhileIdle && doze && !whitelisted) {
      lastAllowWhileIdleAlarmElapsedMs = elapsedNow;
    }
    if (standbyBucket > WorkTiming.STANDBY_ACTIVE) {
      lastStandbyAlarmElapsedMs = elapsedNow;
    }
  }

  String jobDeferredReason(long elapsedNow) {
    return WorkTiming.jobDeferredReason(
        isDozeRestricted(), standbyBucket, elapsedNow, lastStandbyJobElapsedMs);
  }

  long standbyJobRemainingMs(long elapsedNow) {
    return WorkTiming.standbyJobRemainingMs(standbyBucket, elapsedNow, lastStandbyJobElapsedMs);
  }

  void recordJobStarted(long elapsedNow) {
    if (standbyBucket > WorkTiming.STANDBY_ACTIVE) {
      lastStandbyJobElapsedMs = elapsedNow;
    }
  }

  /**
   * Milliseconds from [elapsedNow] until the next Doze maintenance window opens or closes, or
   * {@link Long#MAX_VALUE} when Doze is inactive.
   */
  long nextWindowTransitionInMs(long elapsedNow) {
    if (!doze) return Long.MAX_VALUE;
    if (inMaintenance && maintenanceEndElapsedMs >= 0) {
      return Math.max(0L, maintenanceEndElapsedMs - elapsedNow);
    }
    if (!inMaintenance && nextWindowStartElapsedMs >= 0) {
      return Math.max(0L, nextWindowStartElapsedMs - elapsedNow);
    }
    return Long.MAX_VALUE;
  }

  /**
   * Advances Doze maintenance window state to [elapsedNow], opening or closing a window when due.
   * Returns true if the restriction state changed.
   */
  boolean updateMaintenance(long elapsedNow) {
    if (!doze) return false;
    if (!inMaintenance && nextWindowStartElapsedMs >= 0 && elapsedNow >= nextWindowStartElapsedMs) {
      inMaintenance = true;
      windowsCompleted++;
      maintenanceEndElapsedMs = elapsedNow + WorkTiming.DOZE_MAINTENANCE_DURATION_MS;
      nextWindowStartElapsedMs = -1L;
      applyPlatformState(true);
      if (protocol != null) {
        protocol.event(
            "idle",
            new Protocol.Json()
                .put("state", "maintenance")
                .put("window", windowsCompleted)
                .put("durationMs", WorkTiming.DOZE_MAINTENANCE_DURATION_MS)
                .object());
      }
      return true;
    }
    if (inMaintenance && maintenanceEndElapsedMs >= 0 && elapsedNow >= maintenanceEndElapsedMs) {
      inMaintenance = false;
      windowIndex++;
      maintenanceEndElapsedMs = -1L;
      nextWindowStartElapsedMs = elapsedNow + WorkTiming.dozeMaintenanceIntervalMs(windowIndex);
      applyPlatformState(true);
      if (protocol != null) {
        protocol.event(
            "idle",
            new Protocol.Json()
                .put("state", "doze")
                .put("nextMaintenanceInMs", nextWindowStartElapsedMs - elapsedNow)
                .object());
      }
      return true;
    }
    return false;
  }

  /** The {@code idle} and {@code standby} commands, or null for anything else. */
  JSONObject command(String name, JSONObject c) throws JSONException {
    if ("idle".equals(name)) return idleCommand(c);
    if ("standby".equals(name)) return standbyCommand(c);
    return null;
  }

  static boolean changesUi(String name) {
    return "idle".equals(name) || "standby".equals(name);
  }

  private JSONObject idleCommand(JSONObject c) throws JSONException {
    boolean prevEffectiveIdle = doze && !inMaintenance;
    long now = safeElapsedRealtime();

    if (c.has("whitelist")) {
      whitelisted = c.getBoolean("whitelist");
    } else if (c.has("ignoringBatteryOptimizations")) {
      whitelisted = c.getBoolean("ignoringBatteryOptimizations");
    }

    Boolean requestedDoze = null;
    if (c.has("enabled")) requestedDoze = c.getBoolean("enabled");
    else if (c.has("value")) requestedDoze = c.getBoolean("value");
    else if (c.has("doze")) requestedDoze = c.getBoolean("doze");

    if (requestedDoze != null) {
      boolean next = requestedDoze.booleanValue();
      if (next != doze) {
        doze = next;
        inMaintenance = false;
        windowIndex = 0;
        maintenanceEndElapsedMs = -1L;
        nextWindowStartElapsedMs =
            doze ? now + WorkTiming.dozeMaintenanceIntervalMs(0) : -1L;
        if (!doze) {
          lastAllowWhileIdleAlarmElapsedMs = -1L;
        }
      }
    }

    if (c.has("maintenance")) {
      boolean wantMaint = c.getBoolean("maintenance");
      if (wantMaint && !doze) {
        throw new IllegalArgumentException("cannot enter a maintenance window when not in Doze");
      }
      if (doze && wantMaint != inMaintenance) {
        inMaintenance = wantMaint;
        if (inMaintenance) {
          windowsCompleted++;
          maintenanceEndElapsedMs = now + WorkTiming.DOZE_MAINTENANCE_DURATION_MS;
          nextWindowStartElapsedMs = -1L;
        } else {
          windowIndex++;
          maintenanceEndElapsedMs = -1L;
          nextWindowStartElapsedMs = now + WorkTiming.dozeMaintenanceIntervalMs(windowIndex);
        }
      }
    }

    boolean nextEffectiveIdle = doze && !inMaintenance;
    applyPlatformState(nextEffectiveIdle != prevEffectiveIdle);
    return describeIdle(now);
  }

  private JSONObject standbyCommand(JSONObject c) throws JSONException {
    if (c.has("bucket")) {
      Object raw = c.get("bucket");
      int parsed =
          raw instanceof Number
              ? ((Number) raw).intValue()
              : parseBucket(String.valueOf(raw));
      standbyBucket = parsed;
      if (standbyBucket <= WorkTiming.STANDBY_ACTIVE) {
        lastStandbyAlarmElapsedMs = -1L;
        lastStandbyJobElapsedMs = -1L;
      }
      applyStandbyBucket();
    }
    return describeStandby();
  }

  private void applyPlatformState(boolean broadcast) {
    if (app != null) {
      PowerManager power = app.getSystemService(PowerManager.class);
      if (power != null) {
        ShadowPowerManager shadow = Shadow.extract(power);
        shadow.setIsDeviceIdleMode(doze && !inMaintenance);
        shadow.setIgnoringBatteryOptimizations(app.getPackageName(), whitelisted);
      }
      NetworkSim net = NetworkSim.get();
      if (net != null) {
        net.setDozeRestricted(isDozeRestricted());
      }
      if (broadcast) {
        Intent intent = new Intent(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        if (navigator != null) {
          navigator.broadcast(intent);
        } else {
          app.sendBroadcast(intent);
        }
      }
    }
  }

  private void applyStandbyBucket() {
    if (app == null || Build.VERSION.SDK_INT < 28) return;
    UsageStatsManager usm = app.getSystemService(UsageStatsManager.class);
    if (usm == null) return;
    ShadowUsageStatsManager shadow = Shadow.extract(usm);
    shadow.setCurrentAppStandbyBucket(standbyBucket);
  }

  private JSONObject describeIdle(long now) {
    Long nextMaint =
        doze && !inMaintenance && nextWindowStartElapsedMs >= 0
            ? Math.max(0L, nextWindowStartElapsedMs - now)
            : null;
    return new Protocol.Json()
        .put("idle", doze)
        .put("doze", doze)
        .put("maintenance", inMaintenance)
        .put("whitelisted", whitelisted)
        .put("restricted", isDozeRestricted())
        .put("maintenanceWindows", windowsCompleted)
        .put("nextMaintenanceInMs", nextMaint)
        .object();
  }

  private JSONObject describeStandby() {
    return new Protocol.Json()
        .put("bucket", bucketName(standbyBucket))
        .put("bucketValue", standbyBucket)
        .put("jobIntervalMs", WorkTiming.standbyJobIntervalMs(standbyBucket))
        .put("alarmIntervalMs", WorkTiming.standbyAlarmIntervalMs(standbyBucket))
        .object();
  }

  static int parseBucket(String raw) {
    String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
    switch (norm) {
      case "active":
      case "10":
        return WorkTiming.STANDBY_ACTIVE;
      case "working_set":
      case "workingset":
      case "20":
        return WorkTiming.STANDBY_WORKING_SET;
      case "frequent":
      case "30":
        return WorkTiming.STANDBY_FREQUENT;
      case "rare":
      case "40":
        return WorkTiming.STANDBY_RARE;
      case "restricted":
      case "45":
        return WorkTiming.STANDBY_RESTRICTED;
      default:
        throw new IllegalArgumentException(
            "standby bucket is active, working_set, frequent, rare or restricted, not " + raw);
    }
  }

  static String bucketName(int bucket) {
    if (bucket <= WorkTiming.STANDBY_ACTIVE) return "active";
    if (bucket <= WorkTiming.STANDBY_WORKING_SET) return "working_set";
    if (bucket <= WorkTiming.STANDBY_FREQUENT) return "frequent";
    if (bucket <= WorkTiming.STANDBY_RARE) return "rare";
    return "restricted";
  }

  private static long safeElapsedRealtime() {
    try {
      return SystemClock.elapsedRealtime();
    } catch (Throwable ignored) {
      return System.nanoTime() / 1_000_000L;
    }
  }
}
