package ee.schimke.composeai.simulator.gms.location;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowActivityRecognition;
import ee.schimke.composeai.simulator.shadows.gms.ShadowLocationServices;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Location &amp; Activity Recognition. */
public final class GmsLocationPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsLocation engine;

  @Override
  public String id() {
    return "gms-location";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(ShadowLocationServices.LOCATION_SERVICES, SHADOW_PKG + "ShadowLocationServices")
        .addShadow(
            ShadowActivityRecognition.ACTIVITY_RECOGNITION,
            SHADOW_PKG + "ShadowActivityRecognition");
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    engine = GmsLocation.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    GmsLocation installed = GmsLocation.install(context.application());
    engine = installed;
    context.addControlPanel(new GmsLocationControls(installed));
    // Fused location requests and geofences open the location control panel.
    context.addLocationUsage(installed::inUse);
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("gmsLocation");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsLocation current = engine != null ? engine : GmsLocation.current();
    return current != null ? current.command(payload) : null;
  }
}
