package ee.schimke.composeai.simulator.firebase;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseAnalytics;
import ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseCrashlytics;
import ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseFunctions;
import ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseRemoteConfig;
import java.io.IOException;
import java.util.Set;
import org.json.JSONObject;

/**
 * Simulator plugin for Firebase: Local Emulator Suite wiring and admin APIs, local FCM IPC, and
 * Remote Config / Analytics / Crashlytics capture shadows. Inert when an app does not bundle the
 * Firebase SDKs.
 */
public final class FirebasePlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.firebase.";
  private FirebaseServices services;

  @Override
  public String id() {
    return "firebase";
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(ShadowFirebaseFunctions.TARGET, SHADOW_PKG + "ShadowFirebaseFunctions")
        .addShadow(ShadowFirebaseRemoteConfig.TARGET, SHADOW_PKG + "ShadowFirebaseRemoteConfig")
        .addShadow(ShadowFirebaseAnalytics.TARGET, SHADOW_PKG + "ShadowFirebaseAnalytics")
        .addShadow(ShadowFirebaseCrashlytics.TARGET, SHADOW_PKG + "ShadowFirebaseCrashlytics");
  }

  @Override
  public void onBeforeApplicationCreate(PluginStartupContext context) {
    services = FirebaseServices.installEarly(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    services = FirebaseServices.forApp(context.application());
    context.addControlPanel(new FirebaseControls(services));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("firebase");
  }

  @Override
  public boolean changesUi(String commandName) {
    return false;
  }

  /**
   * Reads answer at once; every other action (a message delivered or a token rotated reaches the
   * app's messaging service, a write or a clear its live listeners) settles.
   */
  @Override
  public boolean changesUi(String commandName, JSONObject payload) {
    switch (payload == null ? "status" : payload.optString("action", "status").trim()) {
      case "":
      case "status":
      case "authListUsers":
      case "authOobCodes":
      case "authVerificationCodes":
      case "firestoreGet":
      case "databaseGet":
      case "fcmToken":
      case "fcmMessages":
      case "remoteConfigGet":
      case "analyticsEvents":
      case "crashlytics":
        return false;
      default:
        return true;
    }
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    if (services == null) {
      throw new IllegalStateException("Firebase plugin has not been started");
    }
    try {
      return services.handleCommand(payload);
    } catch (IOException e) {
      throw new IllegalStateException(e.getMessage(), e);
    }
  }
}
