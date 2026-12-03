package ee.schimke.composeai.simulator.gms.location;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The fused location control panel, over the {@code gmsLocation} command: availability, settings
 * and the recognised activity, in use while the app asks for location or has geofences.
 */
final class GmsLocationControls extends CommandControlPanel {
  private final GmsLocation engine;

  GmsLocationControls(GmsLocation engine) {
    super(GmsLocationControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.describe();
  }

  /**
   * The command reads {@code confidence} only alongside {@code activity}, and an activity alone
   * resets it to 100, so each goes with the other's current value.
   */
  @Override
  protected void command(JSONObject payload) throws Exception {
    if (payload.has("activity") != payload.has("confidence")) {
      JSONObject now = engine.describe();
      if (!payload.has("activity")) payload.put("activity", now.optString("activity", "STILL"));
      if (!payload.has("confidence")) {
        payload.put("confidence", now.optInt("activityConfidence", 100));
      }
    }
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    JSONArray geofences = described.optJSONArray("geofences");
    String geofenceList;
    if (geofences == null || geofences.length() == 0) {
      geofenceList = "None";
    } else {
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < geofences.length(); i++) {
        JSONObject g = geofences.getJSONObject(i);
        if (i > 0) sb.append(", ");
        sb.append(g.optString("id")).append(g.optBoolean("inside") ? " (inside)" : " (outside)");
      }
      geofenceList = sb.toString();
    }
    return new JSONObject()
        .put("confidence", described.optInt("activityConfidence", 100))
        .put("requests", String.valueOf(described.optInt("listeners")))
        .put("geofenceList", geofenceList);
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }
}
