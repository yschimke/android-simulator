package ee.schimke.composeai.simulator.xr;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

/**
 * Android XR Full Space plugin: activates the Jetpack XR {@code SceneRuntime}, {@code
 * RenderingRuntime}, and {@code PerceptionRuntime} providers, the 3D perspective panel compositor,
 * simulated ARCore room planes and anchors, the {@code xr} control-channel command, and the Android
 * XR control panel when running under {@code --form-factor xr}.
 */
public final class XrPlugin implements SimulatorPlugin {

  static final String FORM_FACTOR = "composeai.simulator.formFactor";

  private XrCore core;

  @Override
  public String id() {
    return "xr";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return "xr".equalsIgnoreCase(environment.property(FORM_FACTOR, ""));
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    core = XrCore.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    if (core == null) core = XrCore.install(context.application());
    context.addControlPanel(new XrControls(core));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("xr");
  }

  @Override
  public String commandUsage(String commandName) {
    return "{space?: home|full, yaw?: -180..180, pitch?: -60..60, distance?: 0.5..4.0, "
        + "focus?: panel|none, roomGuides?: bool, passthroughOpacity?: 0..1, "
        + "head?: {x,y,z,yaw,pitch}, action?: reset|enter_full_space|enter_home_space|clear_anchors} "
        + "inspect or control Android XR Full Space, 3D camera, and ARCore head pose";
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    XrCore current = core != null ? core : XrCore.current();
    if (current == null) {
      throw new IllegalStateException("xr: Android XR runtime is not installed");
    }
    return current.command(payload);
  }

  @Override
  public void onClearData(String packageName) {
    XrCore current = core != null ? core : XrCore.current();
    if (current != null) current.clearPersistedData();
  }

  @Override
  public void onShutdown() {
    XrCore.uninstall();
    core = null;
  }
}
