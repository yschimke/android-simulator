package ee.schimke.composeai.simulator.play.core;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.play.ShadowAppUpdateInfo;
import ee.schimke.composeai.simulator.shadows.play.ShadowAppUpdateManagerFactory;
import ee.schimke.composeai.simulator.shadows.play.ShadowReviewManagerFactory;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play Core (In-App Updates and In-App Reviews). */
public final class PlayCorePlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.play.";
  private PlayCore engine;

  @Override
  public String id() {
    return "play-core";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.PLAY_STORE);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(
            ShadowAppUpdateManagerFactory.FACTORY, SHADOW_PKG + "ShadowAppUpdateManagerFactory")
        .addShadow(ShadowAppUpdateInfo.APP_UPDATE_INFO, SHADOW_PKG + "ShadowAppUpdateInfo")
        .addShadow(ShadowReviewManagerFactory.FACTORY, SHADOW_PKG + "ShadowReviewManagerFactory");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = PlayCore.install(context.application(), context);
    context.addControlPanel(new PlayCoreControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("playCore");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    PlayCore current = engine != null ? engine : PlayCore.current();
    return current != null ? current.command(payload) : null;
  }
}
