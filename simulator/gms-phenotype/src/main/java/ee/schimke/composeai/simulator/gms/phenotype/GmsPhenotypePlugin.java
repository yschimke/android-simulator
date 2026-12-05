package ee.schimke.composeai.simulator.gms.phenotype;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowPhenotypeFlag;
import java.util.Set;
import org.json.JSONObject;

/**
 * Opt-in simulator plugin for Google Play services Phenotype / Mendel feature flags.
 *
 * <p><strong>Disabled by default:</strong> activates only when {@code gms-phenotype} is explicitly
 * listed in {@code composeai.simulator.enablePlugins} ({@code --enable-plugin gms-phenotype}) and
 * the simulated image supports GMS.
 */
public final class GmsPhenotypePlugin implements SimulatorPlugin {

  public static final String ID = "gms-phenotype";
  public static final String ENABLE_PROPERTY = "composeai.simulator.enablePlugins";

  private GmsPhenotype engine;

  @Override
  public String id() {
    return ID;
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS) && isExplicitlyEnabled(environment, ID);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox.addShadow(
        ShadowPhenotypeFlag.PHENOTYPE_FLAG_CLASS,
        "ee.schimke.composeai.simulator.shadows.gms.ShadowPhenotypeFlag");
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    engine = GmsPhenotype.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    if (engine == null) {
      engine = GmsPhenotype.install(context.application());
    }
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("phenotype");
  }

  @Override
  public String commandUsage(String commandName) {
    return "{op?: status|set|remove|clear|observed|broadcast, package?, key?, value?, flags?} "
        + "inspect and override GMS Phenotype flags";
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsPhenotype current = engine != null ? engine : GmsPhenotype.current();
    return current != null ? current.command(payload) : null;
  }

  static boolean isExplicitlyEnabled(PluginEnvironment env, String pluginId) {
    String raw = env.property(ENABLE_PROPERTY);
    if (raw == null || raw.isBlank()) return false;
    for (String part : raw.split(",")) {
      if (pluginId.equals(part.trim())) return true;
    }
    return false;
  }
}
