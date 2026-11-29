package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class EngineBaselineTest {

  @After
  public void tearDown() {
    LaunchState.reset();
  }

  @Test
  public void noSectionAppliesNothing() throws Exception {
    EngineBaseline baseline = EngineBaseline.take("pay");
    assertTrue(baseline.isEmpty());
    assertNull(baseline.apply(c -> c));
    JSONObject clear = new JSONObject().put("action", "clear");
    JSONObject reply = new JSONObject();
    assertSame(reply, baseline.afterClear(clear, reply, c -> new JSONObject()));
  }

  @Test
  public void appliesInOrderAndAgainAfterClear() throws Exception {
    LaunchState.load(new JSONObject("{\"pay\":[{\"n\":1},{\"n\":2}]}"));
    EngineBaseline baseline = EngineBaseline.take("pay");
    List<Integer> seen = new ArrayList<>();
    EngineBaseline.Handler handler =
        c -> {
          seen.add(c.getInt("n"));
          return new JSONObject().put("last", c.getInt("n"));
        };
    assertEquals(2, baseline.apply(handler).getInt("last"));
    JSONObject other = new JSONObject();
    assertSame(other, baseline.afterClear(new JSONObject().put("n", 3), other, handler));
    JSONObject cleared = baseline.afterClear(new JSONObject().put("clear", true), other, handler);
    assertEquals(2, cleared.getInt("last"));
    assertEquals(List.of(1, 2, 1, 2), seen);
  }

  @Test(expected = IllegalArgumentException.class)
  public void aClearInTheLaunchStateIsAnError() throws Exception {
    LaunchState.load(new JSONObject("{\"pay\":{\"action\":\"clear\"}}"));
    EngineBaseline.take("pay");
  }

  @Test
  public void aFailingEntryNamesItsSection() throws Exception {
    LaunchState.load(new JSONObject("{\"pay\":{\"outcome\":\"nope\"}}"));
    try {
      EngineBaseline.take("pay")
          .apply(
              c -> {
                throw new IllegalArgumentException("Unknown pay outcome: nope");
              });
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().startsWith("state section 'pay':"));
      return;
    }
    throw new AssertionError("expected a failure");
  }
}
