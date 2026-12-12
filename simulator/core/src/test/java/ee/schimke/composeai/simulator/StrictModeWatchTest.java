package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

/** {@link StrictModeWatch}'s grouping and attribution of violations. */
public class StrictModeWatchTest {

  @After
  public void reset() {
    StrictModeWatch.reset();
  }

  private static StackTraceElement frame(String className, String method) {
    return new StackTraceElement(className, method, className + ".java", 1);
  }

  private static final StackTraceElement[] APP_READ = {
    frame("android.os.strictmode.DiskReadViolation", "<init>"),
    frame("android.os.StrictMode$AndroidBlockGuardPolicy", "onReadFromDisk"),
    frame("android.os.StrictMode$AndroidBlockGuardPolicy", "$$robo$$onReadFromDisk"),
    frame("libcore.io.BlockGuardOs", "stat"),
    frame("android.app.SharedPreferencesImpl", "awaitLoadedLocked"),
    frame("com.example.app.Settings", "load"),
    frame("com.example.app.MainActivity", "onCreate"),
  };

  @Test
  public void groupsByKindAndStackAndStartsAtTheCaller() {
    List<JSONObject> events = new ArrayList<>();
    StrictModeWatch.addListener(events::add);

    StrictModeWatch.record("DiskReadViolation", null, "main", APP_READ);
    StrictModeWatch.record("DiskReadViolation", null, "main", APP_READ);

    JSONObject list = StrictModeWatch.command(new JSONObject());
    assertEquals(2, list.optInt("total"));
    JSONArray violations = list.optJSONArray("violations");
    assertEquals(1, violations.length());
    JSONObject v = violations.optJSONObject(0);
    assertEquals(2, v.optInt("count"));
    assertEquals(
        "android.app.SharedPreferencesImpl.awaitLoadedLocked(android.app.SharedPreferencesImpl.java:1)",
        v.optJSONArray("stack").optString(0));
    // Told once, as it first happened.
    assertEquals(1, events.size());
  }

  @Test
  public void theSimulatorsOwnWorkIsLeftOut() {
    StackTraceElement[] simulator = {
      frame("android.os.StrictMode$AndroidBlockGuardPolicy", "onWriteToDisk"),
      frame("android.app.ContextImpl", "getCacheDir"),
      frame("ee.schimke.composeai.simulator.gms.scanner.GmsScanner", "fixtureDir"),
      frame("com.example.app.MainActivity", "onCreate"),
    };
    StrictModeWatch.record("DiskWriteViolation", null, "main", simulator);

    assertEquals(0, StrictModeWatch.command(new JSONObject()).optInt("total"));
  }

  @Test
  public void attributionSkipsThePlatformAndStopsAtTheFirstOtherFrame() {
    assertTrue(
        StrictModeWatch.simulatorsOwn(
            List.of(
                "java.base/java.io.File.mkdirs(File.java:1)",
                "org.robolectric.shadows.ShadowFoo.bar(ShadowFoo.java:1)")));
    assertFalse(
        StrictModeWatch.simulatorsOwn(
            List.of(
                "android.app.ContextImpl.getCacheDir(ContextImpl.java:1)",
                "okhttp3.Cache.<init>(Cache.kt:1)",
                "ee.schimke.composeai.simulator.Session.handle(Session.java:1)")));
    // Apps in the simulator's organisation namespace (this repository's samples) are still apps.
    assertFalse(
        StrictModeWatch.simulatorsOwn(
            List.of(
                "android.app.ContextImpl.getCacheDir(ContextImpl.java:1)",
                "ee.schimke.composeai.samples.network.MainActivity.onCreate(MainActivity.kt:1)")));
    assertTrue(StrictModeWatch.reporting("android.os.strictmode.CustomViolation"));
    assertFalse(StrictModeWatch.reporting("android.app.ContextImpl"));
  }

  @Test
  public void clearForgets() throws Exception {
    StrictModeWatch.record("DiskReadViolation", "m", "main", APP_READ);

    StrictModeWatch.command(new JSONObject().put("op", "clear"));

    JSONObject list = StrictModeWatch.command(new JSONObject());
    assertEquals(0, list.optJSONArray("violations").length());
    assertNull(list.opt("message"));
  }
}
