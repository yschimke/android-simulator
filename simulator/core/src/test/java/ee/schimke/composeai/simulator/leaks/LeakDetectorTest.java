package ee.schimke.composeai.simulator.leaks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** {@link LeakDetector}'s watching and retention, without a heap dump. */
public class LeakDetectorTest {

  private final List<Object> kept = new ArrayList<>();

  @Before
  public void setUp() {
    LeakDetector.clear();
    LeakDetector.auto(false);
  }

  @After
  public void tearDown() {
    LeakDetector.retainedAfterMs = LeakDetector.RETAINED_AFTER_MS;
    LeakDetector.clear();
  }

  @Test
  public void aWatchedObjectStillReachableWhenDueIsRetained() {
    LeakDetector.retainedAfterMs = 0;
    Object leaked = new Object();
    kept.add(leaked);
    LeakDetector.watch(leaked, "Activity received Activity#onDestroy() callback");
    LeakDetector.watch(new Object(), "collected");

    assertEquals(1, LeakDetector.markRetained());

    JSONObject status = LeakDetector.status();
    JSONArray retained = status.optJSONArray("retained");
    assertEquals(1, retained.length());
    assertEquals("java.lang.Object", retained.optJSONObject(0).optString("className"));
    assertEquals(
        "Activity received Activity#onDestroy() callback",
        retained.optJSONObject(0).optString("description"));
    assertEquals(0, status.optInt("pending"));
    // Marked once: the next check finds nothing new, but the object still awaits analysis, so
    // --detect-leaks' check analyses it even when a `leaks status` marked it first.
    assertEquals(0, LeakDetector.markRetained());
    assertEquals(1, LeakDetector.unanalysed());
  }

  @Test
  public void anObjectWatchedTooRecentlyIsPending() {
    LeakDetector.retainedAfterMs = 60_000;
    Object recent = new Object();
    kept.add(recent);
    LeakDetector.watch(recent, "recent");

    assertEquals(0, LeakDetector.markRetained());
    JSONObject status = LeakDetector.status();
    assertEquals(1, status.optInt("pending"));
    assertEquals(0, status.optJSONArray("retained").length());
  }

  @Test
  public void collectedObjectsAreForgotten() {
    LeakDetector.watch(new Object(), "gone");

    LeakDetector.markRetained();

    assertTrue(LeakDetector.watched().isEmpty());
  }

  @Test
  public void clearForgetsEverything() throws Exception {
    Object leaked = new Object();
    kept.add(leaked);
    LeakDetector.watch(leaked, "kept");

    JSONObject reply = LeakDetector.command(new JSONObject().put("op", "clear"));

    assertTrue(reply.optBoolean("cleared"));
    assertTrue(LeakDetector.watched().isEmpty());
  }

  @Test
  public void theAnalysisAnswerBecomesJson() throws Exception {
    JSONObject json =
        LeakDetector.toJson(
            Map.of(
                "applicationLeaks",
                List.of(Map.of("signature", "abc", "count", 2)),
                "analysisMillis",
                12L));

    assertEquals("abc", json.getJSONArray("applicationLeaks").getJSONObject(0).getString("signature"));
    assertEquals(12L, json.getLong("analysisMillis"));
  }

  @Test
  public void withoutLibLeaksTheAnalyzerIsMissing() {
    String before = System.getProperty(LeakDetector.DIR_PROPERTY);
    System.setProperty(LeakDetector.DIR_PROPERTY, "/nonexistent/lib-leaks");
    try {
      assertTrue(LeakDetector.jars().isEmpty());
    } finally {
      if (before == null) System.clearProperty(LeakDetector.DIR_PROPERTY);
      else System.setProperty(LeakDetector.DIR_PROPERTY, before);
    }
    assertFalse(LeakDetector.waitsForAnalysis(new JSONObject()));
  }
}
