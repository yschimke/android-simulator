package ee.schimke.composeai.simulator.hook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public final class MethodHookTest {

  public static class SampleFlags {
    public boolean isEarlyFeatureEnabled(String key) {
      return false;
    }

    public static int maxTokens() {
      return 100;
    }

    public String tierName() {
      return "free";
    }
  }

  @After
  public void tearDown() {
    MethodHookRegistry.reset();
  }

  @Test
  public void rewritesMethodsAndSupportsLiveToggleViaCommand() throws Exception {
    String clsName = SampleFlags.class.getName();
    String internal = clsName.replace('.', '/');

    MethodHookRegistry.register(
        new JSONObject()
            .put("id", "flag-bool")
            .put("class", clsName)
            .put("method", "isEarlyFeatureEnabled")
            .put("value", true)
            .put("log", true));
    MethodHookRegistry.register(
        new JSONObject()
            .put("id", "flag-int")
            .put("class", clsName)
            .put("method", "maxTokens")
            .put("value", 8192));
    MethodHookRegistry.register(
        new JSONObject()
            .put("id", "flag-str")
            .put("class", clsName)
            .put("method", "tierName")
            .put("value", "pro"));

    assertTrue(MethodHookRegistry.wants(internal + ".class"));

    byte[] original;
    try (InputStream in = SampleFlags.class.getResourceAsStream("/" + internal + ".class")) {
      original = in.readAllBytes();
    }
    byte[] rewritten = MethodHookRewriter.rewrite(internal, original);

    ClassLoader loader =
        new ClassLoader(MethodHookTest.class.getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(clsName)) {
              Class<?> c = defineClass(name, rewritten, 0, rewritten.length);
              if (resolve) resolveClass(c);
              return c;
            }
            return super.loadClass(name, resolve);
          }
        };

    Class<?> hookedClass = loader.loadClass(clsName);
    Object instance = hookedClass.getDeclaredConstructor().newInstance();

    // Overridden values take effect immediately.
    assertTrue((Boolean) hookedClass.getMethod("isEarlyFeatureEnabled", String.class).invoke(instance, "gemini_v2"));
    assertEquals(8192, hookedClass.getMethod("maxTokens").invoke(null));
    assertEquals("pro", hookedClass.getMethod("tierName").invoke(instance));

    // Live toggle via control command: flip boolean to false without reloading class.
    MethodHookRegistry.command(
        new JSONObject().put("op", "set").put("id", "flag-bool").put("value", false));
    assertFalse((Boolean) hookedClass.getMethod("isEarlyFeatureEnabled", String.class).invoke(instance, "gemini_v2"));

    // Clear override -> original method body runs again.
    MethodHookRegistry.command(
        new JSONObject().put("op", "set").put("id", "flag-str").put("clearOverride", true));
    assertEquals("free", hookedClass.getMethod("tierName").invoke(instance));

    // Verify traces recorded arguments.
    JSONObject log = MethodHookRegistry.command(new JSONObject().put("op", "log"));
    assertEquals(2, log.getInt("total"));
    assertEquals("gemini_v2", log.getJSONArray("traces").getJSONObject(0).getJSONArray("args").getString(0));
  }
}
