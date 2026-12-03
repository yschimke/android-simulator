package ee.schimke.composeai.simulator.gms.ads;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowAdvertisingIdClient;
import ee.schimke.composeai.simulator.shadows.gms.ShadowBaseAdView;
import ee.schimke.composeai.simulator.shadows.gms.ShadowMobileAds;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Ads &amp; Advertising ID. */
public final class GmsAdsPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsAds engine;

  @Override
  public String id() {
    return "gms-ads";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(
            ShadowAdvertisingIdClient.ADVERTISING_ID_CLIENT,
            SHADOW_PKG + "ShadowAdvertisingIdClient")
        .addShadow(ShadowMobileAds.MOBILE_ADS, SHADOW_PKG + "ShadowMobileAds")
        .addShadow(ShadowBaseAdView.BASE_AD_VIEW, SHADOW_PKG + "ShadowBaseAdView");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsAds.install(context.application());
    context.addControlPanel(new GmsAdsControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("ads");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsAds current = engine != null ? engine : GmsAds.current();
    return current != null ? current.command(payload) : null;
  }
}
