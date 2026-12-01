package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowTrustedTime;

/** Simulator plugin for Google Play services Trusted Time. */
public final class TrustedTimePlugin implements SimulatorPlugin {

  @Override
  public String id() {
    return "gms-trusted-time";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox.addShadow(
        ShadowTrustedTime.TRUSTED_TIME,
        "ee.schimke.composeai.simulator.shadows.gms.ShadowTrustedTime");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    TrustedTimeSim.install(context.application());
  }
}
