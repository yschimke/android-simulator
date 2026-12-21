package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class PooledBindTest {

  private static final String[] SET = {
    "composeai.simulator.test.pooled",
    Startup.PREFIX + PooledBind.POOLED,
    Startup.PREFIX + PooledBind.BOUND,
    Startup.PREFIX + Startup.APPLICATION,
    Startup.PREFIX + Startup.READY,
    Startup.PREFIX + "asked",
    Startup.CLI_PROPERTY,
  };

  @After
  public void clear() {
    for (String key : SET) System.clearProperty(key);
  }

  @Test
  public void setsTheSessionsPropertiesAndReturnsTheApkThenItsJars() throws JSONException {
    String[] jars =
        PooledBind.apply(
            "{\"bind\":{\"apk\":\"/a/app.apk\",\"classes\":[\"/c/classes.jar\",\"/c/extra.jar\"],"
                + "\"properties\":{\"composeai.simulator.test.pooled\":\"yes\"}}}");
    assertArrayEquals(new String[] {"/a/app.apk", "/c/classes.jar", "/c/extra.jar"}, jars);
    assertEquals("yes", System.getProperty("composeai.simulator.test.pooled"));
  }

  @Test
  public void aLineWithNoApkIsRefused() throws JSONException {
    try {
      PooledBind.apply("{\"bind\":{\"apk\":\"\"}}");
      fail("bound with no apk");
    } catch (IllegalArgumentException expected) {
      // Refused before any property is set.
    }
    try {
      PooledBind.apply("{\"go\":{}}");
      fail("bound a standby's line");
    } catch (JSONException expected) {
      // Not a bind line.
    }
  }

  @Test
  public void startupReportsWhatThePoolPaidAndWhatTheAppDid() throws JSONException {
    System.setProperty(Startup.CLI_PROPERTY, "1000");
    System.setProperty(Startup.PREFIX + PooledBind.POOLED, "3000");
    System.setProperty(Startup.PREFIX + "asked", "9000");
    System.setProperty(Startup.PREFIX + PooledBind.BOUND, "9010");
    System.setProperty(Startup.PREFIX + Startup.APPLICATION, "10500");
    System.setProperty(Startup.PREFIX + Startup.READY, "11300");

    JSONObject startup = Startup.describe();
    assertTrue(startup.getBoolean("pooled"));
    assertFalse(startup.has("jvmMs"));
    assertEquals(2000, startup.getLong("preparedMs"));
    assertEquals(10, startup.getLong("bindWaitMs"));
    assertEquals(1490, startup.getLong("applicationMs"));
    assertEquals(800, startup.getLong("firstActivityMs"));
    assertEquals(2300, startup.getLong("totalMs"));
  }
}
