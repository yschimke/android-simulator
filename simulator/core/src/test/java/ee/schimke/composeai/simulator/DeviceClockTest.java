package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.TimeZone;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class DeviceClockTest {

  private TimeZone originalTz;
  private DeviceClock clock;

  @Before
  public void setUp() {
    originalTz = TimeZone.getDefault();
    DeviceClock.resetCurrent();
    clock = new DeviceClock(null);
  }

  @After
  public void tearDown() {
    TimeZone.setDefault(originalTz);
    DeviceClock.resetCurrent();
  }

  @Test
  public void parseAdvanceSupportsIsoPeriodsDurationsAndShorthand() {
    long june1 = Instant.parse("2026-06-01T09:00:00Z").toEpochMilli();
    ZoneId utc = ZoneId.of("UTC");

    assertEquals(30L * 86_400_000L, DeviceClock.parseAdvanceMs("P30D", june1, utc));
    assertEquals(7L * 86_400_000L, DeviceClock.parseAdvanceMs("P1W", june1, utc));
    assertEquals(2L * 3_600_000L + 30L * 60_000L, DeviceClock.parseAdvanceMs("PT2H30M", june1, utc));
    assertEquals(
        7L * 86_400_000L + 12L * 3_600_000L, DeviceClock.parseAdvanceMs("P7DT12H", june1, utc));
    assertEquals(30L * 86_400_000L, DeviceClock.parseAdvanceMs("30d", june1, utc));
    assertEquals(14L * 86_400_000L, DeviceClock.parseAdvanceMs("2w", june1, utc));
    assertEquals(7_200_000L, DeviceClock.parseAdvanceMs("2h", june1, utc));
    assertEquals(900_000L, DeviceClock.parseAdvanceMs("15m", june1, utc));
    assertEquals(30_000L, DeviceClock.parseAdvanceMs("30s", june1, utc));
    assertEquals(500L, DeviceClock.parseAdvanceMs("500ms", june1, utc));

    assertThrows(
        IllegalArgumentException.class, () -> DeviceClock.parseAdvanceMs("-PT1H", june1, utc));
    assertThrows(
        IllegalArgumentException.class, () -> DeviceClock.parseAdvanceMs("nope", june1, utc));
  }

  @Test
  public void parseAdvanceRespectsDstAndLeapDays() {
    // America/New_York springs forward on 2026-03-08 02:00 EST -> 03:00 EDT (23-hour day).
    ZoneId ny = ZoneId.of("America/New_York");
    long beforeDst = ZonedDateTime.parse("2026-03-08T00:00:00-05:00[America/New_York]").toInstant().toEpochMilli();
    assertEquals(23L * 3_600_000L, DeviceClock.parseAdvanceMs("P1D", beforeDst, ny));
    assertEquals(24L * 3_600_000L, DeviceClock.parseAdvanceMs("PT24H", beforeDst, ny));

    // Leap year: 2024-01-31 + P1M -> 2024-02-29 (29 days).
    long jan31Leap = Instant.parse("2024-01-31T00:00:00Z").toEpochMilli();
    assertEquals(29L * 86_400_000L, DeviceClock.parseAdvanceMs("P1M", jan31Leap, ZoneId.of("UTC")));
  }

  @Test
  public void setTicksAndTurnsAutoTimeOffWhileTimeFreezes() throws Exception {
    long june1 = Instant.parse("2026-06-01T09:00:00Z").toEpochMilli();
    JSONObject setReply = clock.command(new JSONObject().put("set", "2026-06-01T09:00:00Z"));
    assertFalse(clock.isFrozen());
    assertFalse(clock.isAutoTime());
    assertTrue(clock.nowMillis() >= june1);
    assertFalse(setReply.getBoolean("frozen"));
    assertFalse(setReply.getBoolean("autoTime"));

    // Explicit freeze keeps wall clock pinned.
    clock.command(new JSONObject().put("set", "2026-06-01T09:00:00Z").put("freeze", true));
    assertTrue(clock.isFrozen());
    assertEquals(june1, clock.nowMillis());

    // Advance moves frozen clock forward by exact duration and stays frozen.
    JSONObject advReply = clock.command(new JSONObject().put("advance", "P7D"));
    assertEquals(june1 + 7L * 86_400_000L, clock.nowMillis());
    assertEquals(7L * 86_400_000L, advReply.getLong("advancedMs"));
    assertTrue(clock.isFrozen());

    // Reset restores live clock and autoTime.
    JSONObject resetReply = clock.command(new JSONObject().put("reset", true));
    assertFalse(clock.isPinnedOrScaled());
    assertTrue(clock.isAutoTime());
    assertTrue(resetReply.getBoolean("autoTime"));
  }

  @Test
  public void advanceDetectsDstTransitionInTimeZone() throws Exception {
    clock.command(
        new JSONObject()
            .put("timeZone", "America/New_York")
            .put("set", "2026-03-08T01:30:00-05:00")
            .put("freeze", true));
    assertFalse(clock.isDst());
    JSONObject reply = clock.command(new JSONObject().put("advance", "PT2H"));
    assertTrue(clock.isDst());
    assertEquals(1, reply.getInt("dstTransitions"));
    assertEquals(-240, reply.getInt("offsetMinutes"));
  }
}
