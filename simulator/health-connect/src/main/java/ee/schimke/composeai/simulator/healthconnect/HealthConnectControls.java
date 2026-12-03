package ee.schimke.composeai.simulator.healthconnect;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Health Connect control panel, over the {@code healthConnect} command: whether the SDK is
 * available, and what the app has been granted and stored.
 */
final class HealthConnectControls extends CommandControlPanel {
  private static final String PERMISSION_PREFIX = "android.permission.health.";
  private static final int MAX_STATUS = 80;

  private final HealthConnectSim engine;

  HealthConnectControls(HealthConnectSim engine) {
    super(HealthConnectControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.describe();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    return new JSONObject()
        .put("sdkStatus", sdkStatusName(described.optInt("sdkStatus")))
        .put("permissions", permissions(described.optJSONArray("grantedPermissions")))
        .put("records", String.valueOf(described.optInt("recordCount")))
        .put("changes", String.valueOf(described.optInt("changeLogSize")));
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }

  /** The SDK status's name, as the command takes it. */
  private static String sdkStatusName(int status) {
    switch (status) {
      case HealthConnectSim.SDK_UNAVAILABLE:
        return "UNAVAILABLE";
      case HealthConnectSim.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED:
        return "UPDATE_REQUIRED";
      default:
        return "AVAILABLE";
    }
  }

  /** The count and short names of the granted permissions, cut to a status line. */
  private static String permissions(JSONArray granted) {
    int count = granted != null ? granted.length() : 0;
    if (count == 0) return "none";
    StringBuilder line = new StringBuilder().append(count).append(": ");
    for (int i = 0; i < count; i++) {
      String name = granted.optString(i);
      if (name.startsWith(PERMISSION_PREFIX)) name = name.substring(PERMISSION_PREFIX.length());
      String next = (i > 0 ? ", " : "") + name;
      if (line.length() + next.length() > MAX_STATUS) {
        line.append(", ...");
        break;
      }
      line.append(next);
    }
    return line.toString();
  }
}
