package ee.schimke.composeai.simulator.gms.auth;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowFido2ApiClient;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGoogleSignIn;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGoogleSignInClient;
import ee.schimke.composeai.simulator.shadows.gms.ShadowIdentity;
import ee.schimke.composeai.simulator.shadows.gms.ShadowSmsRetriever;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Auth &amp; Identity (One Tap, GoogleSignIn, SMS, FIDO2). */
public final class GmsAuthPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsAuth engine;

  @Override
  public String id() {
    return "gms-auth";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(ShadowIdentity.IDENTITY, SHADOW_PKG + "ShadowIdentity")
        .addShadow(ShadowGoogleSignIn.GOOGLE_SIGN_IN, SHADOW_PKG + "ShadowGoogleSignIn")
        .addShadow(
            ShadowGoogleSignInClient.GOOGLE_SIGN_IN_CLIENT, SHADOW_PKG + "ShadowGoogleSignInClient")
        .addShadow(ShadowSmsRetriever.SMS_RETRIEVER, SHADOW_PKG + "ShadowSmsRetriever")
        .addShadow(ShadowFido2ApiClient.FIDO2_API_CLIENT, SHADOW_PKG + "ShadowFido2ApiClient");
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    engine = GmsAuth.installEarly(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsAuth.install(context.application(), context);
    context.addControlPanel(new GmsAuthControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("auth");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsAuth current = engine != null ? engine : GmsAuth.current();
    return current != null ? current.command(payload) : null;
  }
}
