package ee.schimke.composeai.simulator.glasses;

import ee.schimke.composeai.simulator.GlassesCore;
import ee.schimke.composeai.simulator.GlassesTouchpad;
import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

/**
 * AI glasses: Glasses Core's Projected services for Jetpack XR ({@link GlassesCore}), and the AI
 * glasses control panel. On for a glasses app: a phone launch with a pair of glasses connected
 * ({@code composeai.simulator.projectedGlasses}), or the {@code glimmer} form factor.
 */
public final class GlassesPlugin implements SimulatorPlugin {

  static final String PROJECTED_GLASSES = "composeai.simulator.projectedGlasses";
  static final String FORM_FACTOR = "composeai.simulator.formFactor";

  private GlassesCore core;

  @Override
  public String id() {
    return "glasses";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return Boolean.parseBoolean(environment.property(PROJECTED_GLASSES, "false"))
        || "glimmer".equalsIgnoreCase(environment.property(FORM_FACTOR, ""));
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    core = GlassesCore.install(context.application());
    context.addBindIntentCanonicalizer(GlassesCore::canonicalBindIntent);
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    if (core == null) core = GlassesCore.install(context.application());
    context.addControlPanel(new GlassesControls(core));
  }

  /** The glasses' display: the connected pair's, or the default display of a glasses launch. */
  static int glassesDisplay() {
    return GlassesTouchpad.defaultDisplay();
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("glasses");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GlassesCore current = core != null ? core : GlassesCore.current();
    if (current == null) throw new IllegalStateException("glasses: Glasses Core is not installed");
    return current.command(payload);
  }
}
