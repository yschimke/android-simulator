package ee.schimke.composeai.simulator.firebase;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Firebase control panel, over the {@code firebase} command: the project, its emulators, FCM,
 * Remote Config and telemetry at a glance, with the command's field-free actions as buttons.
 */
final class FirebaseControls extends CommandControlPanel {
  private static final int TOKEN_CHARS = 32;

  private final FirebaseServices services;

  FirebaseControls(FirebaseServices services) {
    super(FirebaseControlsSpec.SPEC);
    this.services = services;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return services.statusJson();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    services.handleCommand(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    JSONObject fcm = described.optJSONObject("fcm");
    JSONObject remoteConfig = described.optJSONObject("remoteConfig");
    int overrides = remoteConfig != null ? remoteConfig.optInt("count") : 0;
    String token = fcm != null ? fcm.optString("token", "") : "";
    if (token.length() > TOKEN_CHARS) token = token.substring(0, TOKEN_CHARS) + "...";
    return new JSONObject()
        .put("project", described.optString("projectId", ""))
        .put("emulators", emulators(described.optJSONObject("wiring")))
        .put("fcmToken", token.isEmpty() ? "none" : token)
        .put("remoteConfig", String.valueOf(overrides))
        .put("analyticsEvents", String.valueOf(described.optInt("analyticsEventCount")))
        .put("crashes", String.valueOf(described.optInt("crashlyticsExceptionCount")));
  }

  @Override
  public boolean isActive() {
    return services.inUse();
  }

  /** The emulator services the app's SDKs are wired to, or "none". */
  private static String emulators(JSONObject wiring) {
    List<String> connected = new ArrayList<>();
    if (wiring != null) {
      Iterator<String> keys = wiring.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        JSONObject entry = wiring.optJSONObject(key);
        String status = entry != null ? entry.optString("status") : "";
        if ("wired".equals(status) || "alreadyConfigured".equals(status)) connected.add(key);
      }
    }
    return connected.isEmpty() ? "none" : String.join(", ", connected);
  }
}
