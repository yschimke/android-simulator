package ee.schimke.composeai.simulator.gms.phenotype;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowNativeCronetProvider;
import ee.schimke.composeai.simulator.shadows.gms.ShadowPlayServicesCronetProvider;
import java.util.Set;
import org.json.JSONObject;

/**
 * Opt-in simulator plugin that steers Cronet clients away from native {@code libcronet.so} and
 * GMS-provided Cronet onto Cronet's pure-Java {@code JavaCronetProvider} ({@code
 * HttpURLConnection}), avoiding {@code UnsatisfiedLinkError} and routing traffic through {@code
 * NetworkGate} and {@code HttpMitmProxy}.
 *
 * <p><strong>Disabled by default:</strong> activates only when {@code cronet-fallback} is
 * explicitly listed in {@code composeai.simulator.enablePlugins} ({@code --enable-plugin
 * cronet-fallback}).
 */
public final class CronetFallbackPlugin implements SimulatorPlugin {

  public static final String ID = "cronet-fallback";

  @Override
  public String id() {
    return ID;
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return GmsPhenotypePlugin.isExplicitlyEnabled(environment, ID);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(
            ShadowNativeCronetProvider.TARGET_CLASS,
            "ee.schimke.composeai.simulator.shadows.gms.ShadowNativeCronetProvider")
        .addShadow(
            ShadowPlayServicesCronetProvider.TARGET_CLASS,
            "ee.schimke.composeai.simulator.shadows.gms.ShadowPlayServicesCronetProvider");
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("cronet");
  }

  @Override
  public String commandUsage(String commandName) {
    return "{op?: status|reset} Cronet Java-fallback shim status";
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    String op = payload.optString("op", "status").trim();
    if ("reset".equals(op)) {
      CronetFallbackState.reset();
    }
    return CronetFallbackState.describe();
  }
}
