package ee.schimke.composeai.simulator.gms.home;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowCommissioningResult;
import ee.schimke.composeai.simulator.shadows.gms.ShadowMatter;
import ee.schimke.composeai.simulator.shadows.gms.ShadowThreadNetwork;
import ee.schimke.composeai.simulator.shadows.gms.ShadowThreadNetworkCredentials;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Home / Matter commissioning and Thread Network. */
public final class GmsHomePlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsHome engine;

  @Override
  public String id() {
    return "gms-home";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(ShadowMatter.MATTER, SHADOW_PKG + "ShadowMatter")
        .addShadow(
            ShadowCommissioningResult.COMMISSIONING_RESULT,
            SHADOW_PKG + "ShadowCommissioningResult")
        .addShadow(ShadowThreadNetwork.THREAD_NETWORK, SHADOW_PKG + "ShadowThreadNetwork")
        .addShadow(
            ShadowThreadNetworkCredentials.THREAD_NETWORK_CREDENTIALS,
            SHADOW_PKG + "ShadowThreadNetworkCredentials");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsHome.install(context.application(), context);
    context.addControlPanel(new GmsHomeControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("gmsHome");
  }

  @Override
  public boolean handlesCommand(String commandName, JSONObject payload) {
    return "gmsHome".equals(commandName)
        || ("home".equals(commandName) && isHomeControlPayload(payload));
  }

  static boolean isHomeControlPayload(JSONObject c) {
    if (c == null || c.length() == 0) return false;
    return c.has("action")
        || c.has("commissionOutcome")
        || c.has("deviceId")
        || c.has("dataset")
        || c.has("datasetHex")
        || c.has("borderAgentId");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsHome current = engine != null ? engine : GmsHome.current();
    return current != null ? current.command(payload) : null;
  }
}
