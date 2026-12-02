package ee.schimke.composeai.simulator.gms.nearby;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowNearby;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Nearby Connections. */
public final class GmsNearbyPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsNearby engine;

  @Override
  public String id() {
    return "gms-nearby";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox.addShadow(ShadowNearby.NEARBY, SHADOW_PKG + "ShadowNearby");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsNearby.install(context.application());
    context.addControlPanel(new GmsNearbyControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("nearby");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsNearby current = engine != null ? engine : GmsNearby.current();
    return current != null ? current.command(payload) : null;
  }
}
