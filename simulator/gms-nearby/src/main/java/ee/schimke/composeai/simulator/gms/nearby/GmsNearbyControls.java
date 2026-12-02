package ee.schimke.composeai.simulator.gms.nearby;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Nearby Connections control panel, over the {@code nearby} command: advertising, discovery
 * and endpoints, in use while the app advertises, discovers or has a connection.
 */
final class GmsNearbyControls extends CommandControlPanel {
  private final GmsNearby engine;

  GmsNearbyControls(GmsNearby engine) {
    super(GmsNearbyControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.describe();
  }

  /**
   * The command's endpoint actions need an {@code endpointId}: a button acts on the oldest pending
   * connection ({@code accept}, {@code reject}) or open one ({@code disconnect}), and does nothing
   * when there is none.
   */
  @Override
  protected void command(JSONObject payload) throws Exception {
    String action = payload.optString("action");
    String list = null;
    if (action.equals("accept") || action.equals("reject")) {
      list = "pendingConnections";
    } else if (action.equals("disconnect")) {
      list = "connectedEndpoints";
    }
    if (list != null && !payload.has("endpointId")) {
      JSONArray endpoints = engine.describe().optJSONArray(list);
      if (endpoints == null || endpoints.length() == 0) return;
      payload.put("endpointId", endpoints.getJSONObject(0).getString("endpointId"));
    }
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    return new JSONObject()
        .put(
            "advertising",
            activity(
                described.optBoolean("advertising"), described.optString("advertisingServiceId")))
        .put(
            "discovering",
            activity(
                described.optBoolean("discovering"), described.optString("discoveryServiceId")))
        .put("discovered", endpoints(described.optJSONArray("discoveredEndpoints")))
        .put("pending", endpoints(described.optJSONArray("pendingConnections")))
        .put("connected", endpoints(described.optJSONArray("connectedEndpoints")));
  }

  private static String activity(boolean on, String serviceId) {
    if (!on) return "Off";
    return serviceId.isEmpty() ? "On" : "On: " + serviceId;
  }

  /** "2: Pixel 8, Tablet": the count and the endpoints' names. */
  private static String endpoints(JSONArray list) throws JSONException {
    if (list == null || list.length() == 0) return "None";
    StringBuilder sb = new StringBuilder().append(list.length()).append(": ");
    for (int i = 0; i < list.length(); i++) {
      JSONObject ep = list.getJSONObject(i);
      if (i > 0) sb.append(", ");
      sb.append(ep.optString("endpointName", ep.optString("endpointId")));
    }
    return sb.toString();
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }
}
