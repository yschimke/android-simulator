package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowRestoreCredential;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Restore Credentials. */
public final class RestoreCredentialPlugin implements SimulatorPlugin {

  private RestoreCredentialSim engine;

  @Override
  public String id() {
    return "gms-restore-credential";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox.addShadow(
        ShadowRestoreCredential.RESTORE_CREDENTIAL,
        "ee.schimke.composeai.simulator.shadows.gms.ShadowRestoreCredential");
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    engine = RestoreCredentialSim.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = RestoreCredentialSim.install(context.application(), context::emitEvent);
    context.addControlPanel(new RestoreCredentialControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("restoreCredential");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    RestoreCredentialSim current = engine != null ? engine : RestoreCredentialSim.current();
    return current != null ? current.command(payload) : null;
  }

  @Override
  public void onClearData(String packageName) {
    RestoreCredentialSim current = engine != null ? engine : RestoreCredentialSim.current();
    if (current != null) current.appDataCleared(packageName);
  }
}
