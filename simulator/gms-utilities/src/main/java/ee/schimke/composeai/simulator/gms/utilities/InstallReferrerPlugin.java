package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.play.ShadowInstallReferrerClient;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play Install Referrer. */
public final class InstallReferrerPlugin implements SimulatorPlugin {

  private InstallReferrerSim engine;

  @Override
  public String id() {
    return "play-install-referrer";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.PLAY_STORE);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(
            ShadowInstallReferrerClient.INSTALL_REFERRER_CLIENT,
            "ee.schimke.composeai.simulator.shadows.play.ShadowInstallReferrerClient")
        .addShadow(
            ShadowInstallReferrerClient.BUILDER,
            "ee.schimke.composeai.simulator.shadows.play.ShadowInstallReferrerClient$ShadowBuilder");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = InstallReferrerSim.install(context.application());
    context.addControlPanel(new InstallReferrerControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("referrer");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    InstallReferrerSim current = engine != null ? engine : InstallReferrerSim.current();
    return current != null ? current.command(payload) : null;
  }
}
