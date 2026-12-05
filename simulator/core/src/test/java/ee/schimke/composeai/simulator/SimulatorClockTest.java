package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.ZonedDateTime;
import org.junit.After;
import org.junit.Test;

/** {@link SimulatorClock}: a face's {@code ZonedDateTime.now()} follows the simulated clock. */
public class SimulatorClockTest {
  @After
  public void clear() {
    SimulatorClock.setOverride(null);
  }

  @Test
  public void aPinnedTimeIsWhatNowReads() {
    // 2026-03-05T10:08:30Z: the date the runtime's screenshot path replaced with the 28th.
    SimulatorClock.setOverride(1772705310000L);
    ZonedDateTime now = SimulatorClock.zonedNow();
    assertEquals(1772705310000L, now.toInstant().toEpochMilli());
    assertEquals(5, now.getDayOfMonth());
    assertEquals(3, now.getMonthValue());
  }

  @Test
  public void withoutAnOverrideItIsTheRealClockWhenNoneIsSimulated() {
    assertNull(SimulatorClock.override());
    long before = System.currentTimeMillis();
    long read = SimulatorClock.zonedNow().toInstant().toEpochMilli();
    assertTrue(read >= before - 1 && read <= System.currentTimeMillis() + 1);
  }

  @Test
  public void anExplicitPinAlwaysRefreshesTheFace() {
    long minute = 1772705340000L; // 10:09:00Z
    assertTrue(SimulatorClock.needsRefresh(null, minute, true));
    // 10:08:59.700 -> 10:09:00.000: under a second, across a minute boundary.
    assertTrue(SimulatorClock.needsRefresh(minute - 300, minute, true));
    assertEquals(false, SimulatorClock.needsRefresh(minute, minute, true));
  }

  @Test
  public void aRunningSimulatedClockRefreshesOncePerSecond() {
    long t = 1772705340000L;
    assertEquals(false, SimulatorClock.needsRefresh(t, t + 400, false));
    assertTrue(SimulatorClock.needsRefresh(t, t + 1000, false));
  }

  @Test
  public void aWallpaperEngineThatAttachesAfterTheFirstRequestIsAwaited() throws Exception {
    // The runtime hands back its interactive instance before the engine reports itself, so the
    // first frame is asked for with no engine: waiting for it (not giving up for good) is what
    // keeps a pushed face on the live frame path rather than the screenshot call.
    java.util.concurrent.atomic.AtomicReference<String> engine =
        new java.util.concurrent.atomic.AtomicReference<>();
    Thread attach =
        new Thread(
            () -> {
              try {
                Thread.sleep(150);
              } catch (InterruptedException e) {
                return;
              }
              engine.set("engine");
            });
    attach.start();
    assertEquals("engine", LiveFrameSource.await(engine::get, 5_000));
    attach.join();
    assertNull(LiveFrameSource.await(() -> null, 100));
  }

  @Test
  public void allJavaTimeAndCalendarHelpersFollowSimulatedClock() {
    long pinned = 1780304400000L; // 2026-06-01T09:00:00Z
    SimulatorClock.setOverride(pinned);
    assertEquals(pinned, SimulatorClock.nowMillis());
    assertEquals(pinned, SimulatorClock.instantNow().toEpochMilli());
    assertEquals(pinned, SimulatorClock.systemUTC().millis());
    assertEquals(pinned, SimulatorClock.systemDefaultZone().millis());
    assertEquals(pinned, SimulatorClock.system(java.time.ZoneOffset.UTC).millis());
    assertEquals(pinned, SimulatorClock.calendarNow().getTimeInMillis());
    assertEquals(2026, SimulatorClock.localDateNow(java.time.ZoneOffset.UTC).getYear());
    assertEquals(6, SimulatorClock.localDateNow(java.time.ZoneOffset.UTC).getMonthValue());
    assertEquals(9, SimulatorClock.localTimeNow(java.time.ZoneOffset.UTC).getHour());
    assertEquals(
        pinned,
        SimulatorClock.offsetDateTimeNow(java.time.ZoneOffset.UTC).toInstant().toEpochMilli());
  }

  @Test
  public void apkClassConverterRewritesAllWallClockCalls() {
    int inv = org.objectweb.asm.Opcodes.INVOKESTATIC;
    assertEquals(
        "nowMillis",
        ApkClassConverter.clockReplacement(inv, "java/lang/System", "currentTimeMillis", "()J"));
    assertEquals(
        "instantNow",
        ApkClassConverter.clockReplacement(inv, "java/time/Instant", "now", "()Ljava/time/Instant;"));
    assertEquals(
        "zonedNow",
        ApkClassConverter.clockReplacement(
            inv, "java/time/ZonedDateTime", "now", "()Ljava/time/ZonedDateTime;"));
    assertEquals(
        "systemUTC",
        ApkClassConverter.clockReplacement(
            inv, "java/time/Clock", "systemUTC", "()Ljava/time/Clock;"));
    assertEquals(
        "calendarNow",
        ApkClassConverter.clockReplacement(
            inv, "java/util/Calendar", "getInstance", "()Ljava/util/Calendar;"));
    assertNull(
        ApkClassConverter.clockReplacement(inv, "java/lang/System", "nanoTime", "()J"));
  }
}
