package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowProviderInstaller;

/** Simulator plugin for Google Play services Security ProviderInstaller. */
public final class ProviderInstallerPlugin implements SimulatorPlugin {

  @Override
  public String id() {
    return "gms-provider-installer";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox.addShadow(
        ShadowProviderInstaller.PROVIDER_INSTALLER,
        "ee.schimke.composeai.simulator.shadows.gms.ShadowProviderInstaller");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    ProviderInstallerSim.install(context.application());
  }
}
