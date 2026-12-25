package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/** The Health Services panel's exercise status lines, from Health Services' own report. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class HealthControlsTest {

  @Test
  public void anActiveExerciseReadsAsItsStateLapsTimeAndTotals() throws Exception {
    JSONObject out = new JSONObject();
    HealthControls.exerciseStatus(
        new JSONObject()
            .put("state", "USER_PAUSED")
            .put("exerciseType", "RUNNING")
            .put("lapCount", 3)
            .put("activeDurationMs", 754_000)
            .put("distanceMeters", 3200.0)
            .put("steps", 4100)
            .put("calories", 275.4),
        out);
    assertEquals("User paused · Running", out.getString("exercise"));
    assertEquals("3", out.getString("laps"));
    assertEquals("12:34", out.getString("activeTime"));
    assertEquals("3.20 km · 4100 steps · 275 kcal", out.getString("exerciseTotals"));
  }

  @Test
  public void noExerciseReadsAsNone() throws Exception {
    JSONObject out = new JSONObject();
    HealthControls.exerciseStatus(new JSONObject().put("state", "UNKNOWN"), out);
    assertEquals("No exercise", out.getString("exercise"));
    assertEquals("—", out.getString("laps"));
  }
}
