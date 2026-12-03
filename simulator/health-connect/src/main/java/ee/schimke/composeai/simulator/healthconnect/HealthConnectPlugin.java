package ee.schimke.composeai.simulator.healthconnect;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.ShadowHealthConnectClient;
import java.util.Set;
import org.json.JSONObject;

/**
 * Simulator plugin for Android Health Connect (Jetpack {@code HealthConnectClient} and Android 14+
 * platform {@code HealthConnectManager}).
 */
public final class HealthConnectPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.";
  private static final String HEALTH_CONNECT_MANAGER = "android.health.connect.HealthConnectManager";
  private HealthConnectSim engine;

  @Override
  public String id() {
    return "health-connect";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supportsHealthConnect();
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(
            ShadowHealthConnectClient.HEALTH_CONNECT_CLIENT,
            SHADOW_PKG + "ShadowHealthConnectClient")
        .addShadow(
            ShadowHealthConnectClient.COMPANION,
            SHADOW_PKG + "ShadowHealthConnectClient$Companion");
    if (environment.supports(SimulatorCapability.HEALTH_CONNECT_PLATFORM)) {
      sandbox.addShadow(
          HEALTH_CONNECT_MANAGER, SHADOW_PKG + "ShadowHealthConnectManager", false);
    }
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = HealthConnectSim.install(context.application());
    context.addControlPanel(new HealthConnectControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("healthConnect");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    HealthConnectSim current = engine != null ? engine : HealthConnectSim.current();
    return current != null ? current.command(payload) : null;
  }
}
