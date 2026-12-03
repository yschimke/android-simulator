package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowBlockstore;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Block Store. */
public final class BlockStorePlugin implements SimulatorPlugin {

  private BlockStoreSim engine;

  @Override
  public String id() {
    return "gms-blockstore";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox.addShadow(
        ShadowBlockstore.BLOCKSTORE,
        "ee.schimke.composeai.simulator.shadows.gms.ShadowBlockstore");
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    engine = BlockStoreSim.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = BlockStoreSim.install(context.application());
    context.addControlPanel(new BlockStoreControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("blockstore");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    BlockStoreSim current = engine != null ? engine : BlockStoreSim.current();
    return current != null ? current.command(payload) : null;
  }
}
