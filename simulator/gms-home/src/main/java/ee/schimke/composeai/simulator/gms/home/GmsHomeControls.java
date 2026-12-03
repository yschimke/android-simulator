package ee.schimke.composeai.simulator.gms.home;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Google Home control panel, over the {@code gmsHome} command: what commissioning does, and
 * the Matter devices and Thread networks the app sees.
 */
final class GmsHomeControls extends CommandControlPanel {
  private final GmsHome engine;

  GmsHomeControls(GmsHome engine) {
    super(GmsHomeControlsSpec.SPEC);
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
    JSONArray devices = described.optJSONArray("devices");
    int count = devices == null ? 0 : devices.length();
    StringBuilder names = new StringBuilder();
    for (int i = 0; i < count; i++) {
      if (i > 0) names.append(", ");
      names.append(devices.getJSONObject(i).optString("deviceName"));
    }
    String deviceText = count == 0 ? "none" : count + ": " + names;
    if (deviceText.length() > 80) deviceText = deviceText.substring(0, 77) + "...";
    String thread = "none";
    JSONArray networks = described.optJSONArray("threadCredentials");
    for (int i = 0; networks != null && i < networks.length(); i++) {
      JSONObject network = networks.getJSONObject(i);
      if (network.optBoolean("preferred")) {
        thread = network.optString("networkName") + " (" + network.optString("borderAgentId") + ")";
        break;
      }
    }
    if ("none".equals(thread) && described.optBoolean("hasPreferredThreadCredentials")) {
      thread = "set";
    }
    return new JSONObject()
        .put("devices", deviceText)
        .put("shares", String.valueOf(described.optInt("shareCount")))
        .put("thread", thread);
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }
}
