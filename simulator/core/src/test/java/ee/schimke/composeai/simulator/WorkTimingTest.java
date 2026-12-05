package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WorkTimingTest {

  /** AlarmManager.ELAPSED_REALTIME_WAKEUP. */
  private static final int ELAPSED_WAKEUP = 2;

  @Test
  public void wallClockAndElapsedAlarmsReadTheirOwnClock() {
    assertTrue(WorkTiming.alarmDue(ELAPSED_WAKEUP, 1_000, 1_000, 0));
    assertFalse(WorkTiming.alarmDue(ELAPSED_WAKEUP, 1_001, 1_000, 5_000));
    assertTrue(WorkTiming.alarmDue(WorkTiming.RTC, 5_000, 0, 5_000));
    assertFalse(WorkTiming.alarmDue(WorkTiming.RTC_WAKEUP, 5_001, 9_999, 5_000));
    assertEquals(-200, WorkTiming.alarmIn(ELAPSED_WAKEUP, 800, 1_000, 0));
  }

  private static WorkTiming.DeviceState online() {
    WorkTiming.DeviceState device = new WorkTiming.DeviceState();
    device.online = true;
    return device;
  }

  @Test
  public void aJobWaitsOutItsLatency() {
    WorkTiming.JobNeeds job = new WorkTiming.JobNeeds();
    job.minLatencyMs = 500;
    assertEquals("latency", WorkTiming.waitingFor(job, online(), 1_000, 1_499));
    assertNull(WorkTiming.waitingFor(job, online(), 1_000, 1_500));
  }

  @Test
  public void constraintsHoldAJobUntilItsDeadline() {
    WorkTiming.JobNeeds job = new WorkTiming.JobNeeds();
    job.network = true;
    job.charging = true;
    job.deadlineMs = 10_000;
    WorkTiming.DeviceState offline = new WorkTiming.DeviceState();
    assertEquals("network", WorkTiming.waitingFor(job, offline, 0, 100));
    assertEquals("charging", WorkTiming.waitingFor(job, online(), 0, 100));
    WorkTiming.DeviceState plugged = online();
    plugged.charging = true;
    assertNull(WorkTiming.waitingFor(job, plugged, 0, 100));
    // Past its deadline a job runs whatever its constraints.
    assertNull(WorkTiming.waitingFor(job, offline, 0, 10_000));
  }

  @Test
  public void unmeteredAndIdleAreConstraintsToo() {
    WorkTiming.JobNeeds job = new WorkTiming.JobNeeds();
    job.network = true;
    job.unmetered = true;
    WorkTiming.DeviceState cellular = online();
    cellular.metered = true;
    assertEquals("unmetered network", WorkTiming.waitingFor(job, cellular, 0, 0));
    assertNull(WorkTiming.waitingFor(job, online(), 0, 0));
    WorkTiming.JobNeeds idle = new WorkTiming.JobNeeds();
    idle.idle = true;
    assertEquals("idle", WorkTiming.waitingFor(idle, online(), 0, 0));
  }

  @Test
  public void aCellularJobNeedsACellularNetwork() {
    WorkTiming.JobNeeds job = new WorkTiming.JobNeeds();
    job.network = true;
    job.cellular = true;
    assertEquals("cellular network", WorkTiming.waitingFor(job, online(), 0, 0));
    WorkTiming.DeviceState cellular = online();
    cellular.cellular = true;
    assertNull(WorkTiming.waitingFor(job, cellular, 0, 0));
  }

  @Test
  public void aRetryWaitsOutItsBackoff() {
    // Jobs puts a retry's scheduled time in the future, by its backoff.
    WorkTiming.JobNeeds job = new WorkTiming.JobNeeds();
    assertEquals("latency", WorkTiming.waitingFor(job, online(), 30_000, 10_000));
    assertNull(WorkTiming.waitingFor(job, online(), 30_000, 30_000));
  }

  @Test
  public void aPeriodicJobRunsOncePerInterval() {
    WorkTiming.JobNeeds job = new WorkTiming.JobNeeds();
    job.periodic = true;
    job.intervalMs = 900_000;
    assertEquals("latency", WorkTiming.waitingFor(job, online(), 0, 899_999));
    assertNull(WorkTiming.waitingFor(job, online(), 0, 900_000));
  }

  @Test
  public void nextJobInMsComputesRemainingLatencyAndDeadline() {
    WorkTiming.JobNeeds job = new WorkTiming.JobNeeds();
    job.minLatencyMs = 5_000;
    job.network = true;
    assertEquals(4_000L, WorkTiming.nextJobInMs(job, online(), 1_000, 2_000));
    assertEquals(0L, WorkTiming.nextJobInMs(job, online(), 1_000, 7_000));

    WorkTiming.DeviceState offline = new WorkTiming.DeviceState();
    assertEquals(Long.MAX_VALUE, WorkTiming.nextJobInMs(job, offline, 1_000, 2_000));
    job.deadlineMs = 10_000;
    assertEquals(9_000L, WorkTiming.nextJobInMs(job, offline, 1_000, 2_000));
  }

  @Test
  public void dozeDefersStandardAlarmsAndJobsAndThrottlesAllowWhileIdle() {
    // Standard alarm is deferred in Doze.
    assertEquals(
        "doze",
        WorkTiming.alarmDeferredReason(
            true, false, false, 10_000, -1, WorkTiming.STANDBY_ACTIVE, -1));
    // AlarmClock always fires in Doze.
    assertNull(
        WorkTiming.alarmDeferredReason(
            true, false, true, 10_000, -1, WorkTiming.STANDBY_ACTIVE, -1));
    // First allowWhileIdle alarm fires; a second within 9 minutes is throttled.
    assertNull(
        WorkTiming.alarmDeferredReason(
            true, true, false, 10_000, -1, WorkTiming.STANDBY_ACTIVE, -1));
    assertEquals(
        "doze throttle",
        WorkTiming.alarmDeferredReason(
            true, true, false, 10_000 + 60_000, 10_000, WorkTiming.STANDBY_ACTIVE, -1));
    assertNull(
        WorkTiming.alarmDeferredReason(
            true,
            true,
            false,
            10_000 + WorkTiming.DOZE_ALLOW_WHILE_IDLE_THROTTLE_MS,
            10_000,
            WorkTiming.STANDBY_ACTIVE,
            -1));
    // Jobs are deferred in Doze.
    assertEquals("doze", WorkTiming.jobDeferredReason(true, WorkTiming.STANDBY_ACTIVE, 10_000, -1));
  }

  @Test
  public void appStandbyBucketsThrottleJobsAndAlarms() {
    assertEquals(0L, WorkTiming.standbyJobIntervalMs(WorkTiming.STANDBY_ACTIVE));
    assertEquals(2 * 3_600_000L, WorkTiming.standbyJobIntervalMs(WorkTiming.STANDBY_WORKING_SET));
    assertEquals(8 * 3_600_000L, WorkTiming.standbyJobIntervalMs(WorkTiming.STANDBY_FREQUENT));
    assertEquals(24 * 3_600_000L, WorkTiming.standbyJobIntervalMs(WorkTiming.STANDBY_RARE));
    assertEquals(24 * 3_600_000L, WorkTiming.standbyJobIntervalMs(WorkTiming.STANDBY_RESTRICTED));

    assertNull(WorkTiming.jobDeferredReason(false, WorkTiming.STANDBY_RARE, 1_000, -1));
    assertEquals(
        "standby",
        WorkTiming.jobDeferredReason(false, WorkTiming.STANDBY_RARE, 1_000 + 3_600_000L, 1_000));
    assertNull(
        WorkTiming.jobDeferredReason(
            false, WorkTiming.STANDBY_RARE, 1_000 + 24 * 3_600_000L, 1_000));

    assertEquals(WorkTiming.STANDBY_ACTIVE, PowerIdle.parseBucket("active"));
    assertEquals(WorkTiming.STANDBY_WORKING_SET, PowerIdle.parseBucket("working_set"));
    assertEquals(WorkTiming.STANDBY_RARE, PowerIdle.parseBucket("rare"));
    assertEquals("rare", PowerIdle.bucketName(WorkTiming.STANDBY_RARE));
  }
}
