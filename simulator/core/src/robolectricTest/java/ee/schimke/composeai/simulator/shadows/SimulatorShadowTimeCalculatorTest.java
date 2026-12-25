package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.text.format.Time;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowTimeCalculator.class)
public class SimulatorShadowTimeCalculatorTest {

  @Test
  public void timeKnowsAZonesSummerAndWinterOffsets() {
    long summer = ZonedDateTime.of(2026, 7, 1, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli();
    long winter = ZonedDateTime.of(2026, 1, 1, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli();
    Time time = new Time("America/New_York");

    time.set(summer);
    assertEquals(8, time.hour);
    assertEquals(1, time.isDst);
    assertEquals(-4 * 3600, time.gmtoff);

    time.set(winter);
    assertEquals(7, time.hour);
    assertEquals(0, time.isDst);
    assertEquals(-5 * 3600, time.gmtoff);
  }

  @Test
  public void utcAndAFixedZoneHaveNoTransitions() {
    Time time = new Time("UTC");
    time.set(0L);
    assertEquals(0, time.hour);
    Time tokyo = new Time("Asia/Tokyo");
    tokyo.set(0L);
    assertEquals(9, tokyo.hour);
  }

  @Test
  public void aYearFarAheadFollowsTheCurrentRules() {
    long summer2036 =
        ZonedDateTime.of(2036, 7, 1, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli();
    Time time = new Time("Europe/Paris");
    time.set(summer2036);
    assertEquals(14, time.hour);
    assertTrue(time.isDst > 0);
  }
}
