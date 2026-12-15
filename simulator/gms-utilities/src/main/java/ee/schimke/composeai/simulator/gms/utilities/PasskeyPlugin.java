package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

/**
 * Simulator plugin for Google Password Manager's passkeys: Credential Manager's passkey provider on
 * a phone with Play services ({@link PasskeySim}).
 */
public final class PasskeyPlugin implements SimulatorPlugin {

  private PasskeySim engine;

  @Override
  public String id() {
    return "gms-passkeys";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    engine = PasskeySim.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = PasskeySim.install(context.application());
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("passkeys");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    PasskeySim current = engine != null ? engine : PasskeySim.current();
    return current != null ? current.command(payload) : null;
  }
}
