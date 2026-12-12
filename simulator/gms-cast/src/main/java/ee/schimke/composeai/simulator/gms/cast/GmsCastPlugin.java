package ee.schimke.composeai.simulator.gms.cast;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowCastButtonFactory;
import ee.schimke.composeai.simulator.shadows.gms.ShadowCastContext;
import ee.schimke.composeai.simulator.shadows.gms.ShadowCastDevice;
import ee.schimke.composeai.simulator.shadows.gms.ShadowCastSession;
import ee.schimke.composeai.simulator.shadows.gms.ShadowRemoteMediaClient;
import ee.schimke.composeai.simulator.shadows.gms.ShadowSession;
import ee.schimke.composeai.simulator.shadows.gms.ShadowSessionManager;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Cast. */
public final class GmsCastPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsCast engine;

  @Override
  public String id() {
    return "gms-cast";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(ShadowCastContext.CAST_CONTEXT, SHADOW_PKG + "ShadowCastContext")
        .addShadow(
            ShadowCastButtonFactory.CAST_BUTTON_FACTORY, SHADOW_PKG + "ShadowCastButtonFactory")
        .addShadow(ShadowSessionManager.SESSION_MANAGER, SHADOW_PKG + "ShadowSessionManager")
        .addShadow(ShadowSession.SESSION, SHADOW_PKG + "ShadowSession")
        .addShadow(ShadowCastSession.CAST_SESSION, SHADOW_PKG + "ShadowCastSession")
        .addShadow(ShadowCastDevice.CAST_DEVICE, SHADOW_PKG + "ShadowCastDevice")
        .addShadow(
            ShadowRemoteMediaClient.REMOTE_MEDIA_CLIENT, SHADOW_PKG + "ShadowRemoteMediaClient");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsCast.install(context.application());
    engine.setEvents(context::emitEvent);
    context.addControlPanel(new GmsCastControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("cast");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsCast current = engine != null ? engine : GmsCast.current();
    return current != null ? current.command(payload) : null;
  }
}
