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

  @Test
  public void controlSpecCoercesValuesIntoRange() {
    ControlSpec steps = ControlSpec.integer("steps", "Steps", 0, 100_000);
    assertEquals(1200L, steps.coerce(1200));
    assertEquals(1200L, steps.coerce(1200.0));
    assertEquals(42L, steps.coerce("42"));
    assertThrows(IllegalArgumentException.class, () -> steps.coerce(-1));
    assertThrows(IllegalArgumentException.class, () -> steps.coerce(1.5));
    assertThrows(IllegalArgumentException.class, () -> steps.coerce(true));

    ControlSpec lat = ControlSpec.number("lat", "Latitude", -90, 90, 0.0001).withUnit("°");
    assertEquals(51.5, lat.coerce(51.5));
    assertThrows(IllegalArgumentException.class, () -> lat.coerce(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> lat.coerce(91));

    assertEquals(Boolean.TRUE, ControlSpec.toggle("on", "On").coerce(true));
    assertEquals("walk", ControlSpec.choice("mode", "Mode", "walk", "run").coerce("walk"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ControlSpec.choice("mode", "Mode", "walk").coerce("swim"));
    assertThrows(
        IllegalArgumentException.class, () -> ControlSpec.text("name", "Name", 3).coerce("long"));
    assertThrows(IllegalArgumentException.class, () -> ControlSpec.toggle("bad key", "x"));
  }

  @Test
  public void controlSpecWireForm() throws Exception {
    JSONObject json =
        ControlSpec.number("lat", "Latitude", -90, 90, 0.5).withUnit("°").inGroup("Fix").toJson();
    assertEquals("number", json.getString("type"));
    assertEquals(-90, json.getLong("min"));
    assertEquals(0.5, json.getDouble("step"), 0);
    assertEquals("°", json.getString("unit"));
    assertEquals("Fix", json.getString("group"));
    assertEquals(
        2, ControlSpec.choice("m", "M", "a", "b").toJson().getJSONArray("options").length());
    assertFalse(ControlSpec.toggle("on", "On").toJson().has("min"));
  }
}
