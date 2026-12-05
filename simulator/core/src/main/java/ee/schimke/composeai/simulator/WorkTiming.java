package ee.schimke.composeai.simulator;

/**
 * When an alarm or a job is due, decided as {@code AlarmManagerService} and {@code
 * JobSchedulerService} decide it, without the framework: plain Java, so the rules are tested
 * without a sandbox. {@link Alarms} and {@link Jobs} feed it the clocks and the device's state.
 */
final class WorkTiming {

  /** {@code AlarmManager.RTC_WAKEUP} / {@code RTC}: wall-clock alarm types; the others elapsed. */
  static final int RTC_WAKEUP = 0;

  static final int RTC = 1;

  /** Whether an alarm of [type] set for [triggerAt] is due at these clocks. */
  static boolean alarmDue(int type, long triggerAt, long elapsedNow, long wallNow) {
    boolean wall = type == RTC_WAKEUP || type == RTC;
    return triggerAt <= (wall ? wallNow : elapsedNow);
  }

  /** How long until that alarm is due, negative when overdue. */
  static long alarmIn(int type, long triggerAt, long elapsedNow, long wallNow) {
    boolean wall = type == RTC_WAKEUP || type == RTC;
    return triggerAt - (wall ? wallNow : elapsedNow);
  }

  /** What a job asks for, read off its {@code JobInfo}. */
  static final class JobNeeds {
    long minLatencyMs;
    /** {@code JobInfo.getMaxExecutionDelayMillis}, 0 for none. */
    long deadlineMs;
    boolean network;
    boolean unmetered;
    /** {@code NETWORK_TYPE_CELLULAR}: a cellular network, not merely any. */
    boolean cellular;
    boolean charging;
    boolean idle;
    boolean periodic;
    long intervalMs;
  }

  /** The device, as far as a job's constraints go. */
  static final class DeviceState {
    boolean online;
    boolean metered;
    boolean cellular;
    boolean charging;
    boolean idle;
  }

  /** App Standby bucket constants matching {@code UsageStatsManager.STANDBY_BUCKET_*}. */
  static final int STANDBY_ACTIVE = 10;

  static final int STANDBY_WORKING_SET = 20;
  static final int STANDBY_FREQUENT = 30;
  static final int STANDBY_RARE = 40;
  static final int STANDBY_RESTRICTED = 45;

  /** Android Doze throttle between {@code set*AndAllowWhileIdle} alarms for one app (9 min). */
  static final long DOZE_ALLOW_WHILE_IDLE_THROTTLE_MS = 9 * 60_000L;

  /** Android Doze maintenance window intervals: 1h, 2h, 4h, then every 6h. */
  static final long[] DOZE_MAINTENANCE_INTERVALS_MS = {
    60 * 60_000L, 2 * 60 * 60_000L, 4 * 60 * 60_000L, 6 * 60 * 60_000L
  };

  /** Length of each Doze maintenance window (5 min). */
  static final long DOZE_MAINTENANCE_DURATION_MS = 5 * 60_000L;

  /**
   * Why the job scheduled at [scheduledAt] does not run at [now], or null when it runs: its
   * latency first; then, until its deadline passes (which runs it whatever its constraints), each
   * constraint the device does not meet.
   */
  static String waitingFor(JobNeeds job, DeviceState device, long scheduledAt, long now) {
    long since = now - scheduledAt;
    long latency = job.periodic ? Math.max(job.minLatencyMs, job.intervalMs) : job.minLatencyMs;
    if (since < latency) return "latency";
    if (job.deadlineMs > 0 && since >= job.deadlineMs) return null;
    if (job.network && !device.online) return "network";
    if (job.unmetered && device.metered) return "unmetered network";
    if (job.cellular && !device.cellular) return "cellular network";
    if (job.charging && !device.charging) return "charging";
    if (job.idle && !device.idle) return "idle";
    return null;
  }

  /**
   * Milliseconds from [now] until [job] scheduled at [scheduledAt] becomes runnable under [device],
   * or {@link Long#MAX_VALUE} if blocked by an unmet constraint with no deadline.
   */
  static long nextJobInMs(JobNeeds job, DeviceState device, long scheduledAt, long now) {
    long since = now - scheduledAt;
    long latency = job.periodic ? Math.max(job.minLatencyMs, job.intervalMs) : job.minLatencyMs;
    boolean constraintsMet =
        (!job.network || device.online)
            && (!job.unmetered || !device.metered)
            && (!job.cellular || device.cellular)
            && (!job.charging || device.charging)
            && (!job.idle || device.idle);
    if (constraintsMet) {
      return Math.max(0L, latency - since);
    }
    if (job.deadlineMs > 0) {
      long target = Math.max(latency, job.deadlineMs);
      return Math.max(0L, target - since);
    }
    return Long.MAX_VALUE;
  }

  /** Minimum interval between deferred jobs for an App Standby [bucket], or 0 when unrestricted. */
  static long standbyJobIntervalMs(int bucket) {
    if (bucket <= STANDBY_ACTIVE) return 0L;
    if (bucket <= STANDBY_WORKING_SET) return 2 * 60 * 60_000L;
    if (bucket <= STANDBY_FREQUENT) return 8 * 60 * 60_000L;
    return 24 * 60 * 60_000L;
  }

  /** Minimum interval between alarms for an App Standby [bucket], or 0 when unrestricted. */
  static long standbyAlarmIntervalMs(int bucket) {
    if (bucket <= STANDBY_ACTIVE) return 0L;
    if (bucket <= STANDBY_WORKING_SET) return 6 * 60_000L;
    if (bucket <= STANDBY_FREQUENT) return 2 * 60 * 60_000L;
    return 24 * 60 * 60_000L;
  }

  /** Why an alarm is deferred by Doze or App Standby at [elapsedNow], or null when it may fire. */
  static String alarmDeferredReason(
      boolean dozeRestricted,
      boolean allowWhileIdle,
      boolean alarmClock,
      long elapsedNow,
      long lastAllowWhileIdleAt,
      int standbyBucket,
      long lastStandbyAlarmAt) {
    if (alarmClock) return null;
    if (dozeRestricted) {
      if (!allowWhileIdle) return "doze";
      if (lastAllowWhileIdleAt >= 0
          && (elapsedNow - lastAllowWhileIdleAt) < DOZE_ALLOW_WHILE_IDLE_THROTTLE_MS) {
        return "doze throttle";
      }
    }
    long standbyInterval = standbyAlarmIntervalMs(standbyBucket);
    if (standbyInterval > 0
        && lastStandbyAlarmAt >= 0
        && (elapsedNow - lastStandbyAlarmAt) < standbyInterval) {
      return "standby";
    }
    return null;
  }

  /** Milliseconds until an alarm's Doze/Standby throttle expires, or 0 if not throttled. */
  static long alarmThrottleRemainingMs(
      boolean dozeRestricted,
      boolean allowWhileIdle,
      boolean alarmClock,
      long elapsedNow,
      long lastAllowWhileIdleAt,
      int standbyBucket,
      long lastStandbyAlarmAt) {
    if (alarmClock) return 0L;
    long wait = 0L;
    if (dozeRestricted) {
      if (!allowWhileIdle) return Long.MAX_VALUE;
      if (lastAllowWhileIdleAt >= 0) {
        wait =
            Math.max(
                wait, DOZE_ALLOW_WHILE_IDLE_THROTTLE_MS - (elapsedNow - lastAllowWhileIdleAt));
      }
    }
    long standbyInterval = standbyAlarmIntervalMs(standbyBucket);
    if (standbyInterval > 0 && lastStandbyAlarmAt >= 0) {
      wait = Math.max(wait, standbyInterval - (elapsedNow - lastStandbyAlarmAt));
    }
    return wait;
  }

  /** Why a job is deferred by Doze or App Standby at [elapsedNow], or null when it may run. */
  static String jobDeferredReason(
      boolean dozeRestricted, int standbyBucket, long elapsedNow, long lastStandbyJobAt) {
    if (dozeRestricted) return "doze";
    long standbyInterval = standbyJobIntervalMs(standbyBucket);
    if (standbyInterval > 0
        && lastStandbyJobAt >= 0
        && (elapsedNow - lastStandbyJobAt) < standbyInterval) {
      return "standby";
    }
    return null;
  }

  /** Milliseconds until App Standby allows the next job, or 0 when unrestricted. */
  static long standbyJobRemainingMs(int standbyBucket, long elapsedNow, long lastStandbyJobAt) {
    long interval = standbyJobIntervalMs(standbyBucket);
    if (interval <= 0 || lastStandbyJobAt < 0) return 0L;
    return Math.max(0L, interval - (elapsedNow - lastStandbyJobAt));
  }

  /** Interval until the [windowIndex]-th Doze maintenance window (0-indexed). */
  static long dozeMaintenanceIntervalMs(int windowIndex) {
    int idx = Math.max(0, Math.min(windowIndex, DOZE_MAINTENANCE_INTERVALS_MS.length - 1));
    return DOZE_MAINTENANCE_INTERVALS_MS[idx];
  }

  private WorkTiming() {}
}
