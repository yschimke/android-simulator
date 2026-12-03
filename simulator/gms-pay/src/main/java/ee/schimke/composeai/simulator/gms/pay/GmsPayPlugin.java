package ee.schimke.composeai.simulator.gms.pay;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowPay;
import ee.schimke.composeai.simulator.shadows.gms.ShadowPaymentsClient;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Pay &amp; Wallet. */
public final class GmsPayPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsPay engine;

  @Override
  public String id() {
    return "gms-pay";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(ShadowPaymentsClient.PAYMENTS_CLIENT, SHADOW_PKG + "ShadowPaymentsClient")
        .addShadow(ShadowPay.PAY, SHADOW_PKG + "ShadowPay");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsPay.install(context.application(), context);
    context.addControlPanel(new GmsPayControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("pay");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsPay current = engine != null ? engine : GmsPay.current();
    return current != null ? current.command(payload) : null;
  }
}
