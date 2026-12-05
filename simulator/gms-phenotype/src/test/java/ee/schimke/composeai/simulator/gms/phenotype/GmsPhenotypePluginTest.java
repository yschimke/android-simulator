package ee.schimke.composeai.simulator.gms.phenotype;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public final class GmsPhenotypePluginTest {

  @After
  public void tearDown() {
    GmsPhenotype.resetGlobal();
    CronetFallbackState.reset();
  }

  @Test
  public void pluginsAreDisabledByDefault() {
    PluginEnvironment defaultEnv = env(true, null);
    assertFalse(new GmsPhenotypePlugin().isEnabled(defaultEnv));
    assertFalse(new CronetFallbackPlugin().isEnabled(defaultEnv));

    PluginEnvironment otherEnabled = env(true, "some-other-plugin");
    assertFalse(new GmsPhenotypePlugin().isEnabled(otherEnabled));
    assertFalse(new CronetFallbackPlugin().isEnabled(otherEnabled));
  }

  @Test
  public void pluginsActivateOnlyWhenExplicitlyEnabled() {
    PluginEnvironment bothEnabled = env(true, "gms-phenotype,cronet-fallback");
    assertTrue(new GmsPhenotypePlugin().isEnabled(bothEnabled));
    assertTrue(new CronetFallbackPlugin().isEnabled(bothEnabled));

    // gms-phenotype still requires GMS capability even if opted in.
    PluginEnvironment noGms = env(false, "gms-phenotype,cronet-fallback");
    assertFalse(new GmsPhenotypePlugin().isEnabled(noGms));
    assertTrue(new CronetFallbackPlugin().isEnabled(noGms));
  }

  @Test
  public void phenotypeStoreOverridesAndTracksObservedFlags() throws Exception {
    GmsPhenotype store = new GmsPhenotype(null);
    store.command(
        new JSONObject()
            .put("op", "set")
            .put("package", "com.google.android.apps.bard")
            .put("flags", new JSONObject().put("enable_live_ui", true).put("max_turns", 50)));
    store.setFlag("*", "global_debug", true);

    assertEquals(true, store.lookup("com.google.android.apps.bard", "enable_live_ui"));
    assertEquals(true, store.lookup("com.google.android.apps.bard", "global_debug"));
    assertEquals(null, store.lookup("com.google.android.apps.bard", "unknown_flag"));

    JSONObject obs = store.command(new JSONObject().put("op", "observed"));
    String observedStr = obs.getJSONObject("observed").getJSONArray("com.google.android.apps.bard").toString();
    assertTrue(observedStr.contains("enable_live_ui"));
    assertTrue(observedStr.contains("unknown_flag"));
  }

  @Test
  public void cronetFallbackStateTracksSuppressions() throws Exception {
    CronetFallbackState.recordNativeSuppressed("org.chromium.net.impl.NativeCronetProvider");
    CronetFallbackState.recordPlayServicesSuppressed("com.google.android.gms.net.PlayServicesCronetProvider");
    CronetFallbackPlugin plugin = new CronetFallbackPlugin();
    JSONObject status = plugin.handleCommand("cronet", new JSONObject().put("op", "status"));
    assertEquals(1, status.getLong("nativeSuppressed"));
    assertEquals(1, status.getLong("playServicesSuppressed"));

    JSONObject reset = plugin.handleCommand("cronet", new JSONObject().put("op", "reset"));
    assertEquals(0, reset.getLong("nativeSuppressed"));
    assertEquals(0, reset.getLong("playServicesSuppressed"));
  }

  private static PluginEnvironment env(boolean gms, String enableProp) {
    return new PluginEnvironment() {
      @Override
      public String imageProfile() {
        return gms ? "google_apis_playstore" : "default";
      }

      @Override
      public int apiLevel() {
        return 35;
      }

      @Override
      public boolean supports(SimulatorCapability capability) {
        return gms && capability == SimulatorCapability.GMS;
      }

      @Override
      public String property(String key) {
        return GmsPhenotypePlugin.ENABLE_PROPERTY.equals(key) ? enableProp : null;
      }
    };
  }
}
