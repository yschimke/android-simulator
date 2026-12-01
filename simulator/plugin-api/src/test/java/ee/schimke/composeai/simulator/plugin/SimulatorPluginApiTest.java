package ee.schimke.composeai.simulator.plugin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class SimulatorPluginApiTest {

  private static PluginEnvironment env(
      String profile, int sdk, Set<SimulatorCapability> caps, Map<String, String> props) {
    return new PluginEnvironment() {
      @Override
      public String imageProfile() {
        return profile;
      }

      @Override
      public int apiLevel() {
        return sdk;
      }

      @Override
      public boolean supports(SimulatorCapability capability) {
        return caps.contains(capability);
      }

      @Override
      public String property(String key) {
        return props.get(key);
      }
    };
  }

  @Test
  public void defaultPluginBehavior() {
    SimulatorPlugin plugin = () -> "example";
    PluginEnvironment e =
        env("google_apis_playstore", 36, EnumSet.of(SimulatorCapability.GMS), Map.of());

    assertEquals("example", plugin.id());
    assertEquals(0, plugin.order());
    assertTrue(plugin.isEnabled(e));
    assertTrue(plugin.commandNames().isEmpty());
    assertFalse(plugin.handlesCommand("anything", new JSONObject()));
    assertFalse(plugin.changesUi("anything"));
    assertThrows(
        IllegalArgumentException.class, () -> plugin.handleCommand("anything", new JSONObject()));
  }

  @Test
  public void commandNamesDriveDefaults() {
    SimulatorPlugin plugin =
        new SimulatorPlugin() {
          @Override
          public String id() {
            return "custom";
          }

          @Override
          public Set<String> commandNames() {
            return Set.of("customCmd");
          }
        };

    assertTrue(plugin.handlesCommand("customCmd", new JSONObject()));
    assertFalse(plugin.handlesCommand("other", new JSONObject()));
    assertTrue(plugin.changesUi("customCmd"));
    assertFalse(plugin.changesUi("other"));
  }

  @Test
  public void environmentHealthConnectAndPropertyDefaults() {
    PluginEnvironment platformOnly =
        env(
            "aosp",
            34,
            EnumSet.of(SimulatorCapability.HEALTH_CONNECT_PLATFORM),
            Map.of("k", "v", "empty", ""));
    assertTrue(platformOnly.supportsHealthConnect());
    assertEquals("v", platformOnly.property("k", "fallback"));
    assertEquals("fallback", platformOnly.property("empty", "fallback"));
    assertEquals("fallback", platformOnly.property("missing", "fallback"));

    PluginEnvironment playAppOnly =
        env("google_apis_playstore", 33, EnumSet.of(SimulatorCapability.HEALTH_CONNECT_PLAY_APP), Map.of());
    assertTrue(playAppOnly.supportsHealthConnect());

    PluginEnvironment neither = env("aosp", 33, EnumSet.noneOf(SimulatorCapability.class), Map.of());
    assertFalse(neither.supportsHealthConnect());
  }
}
