package ee.schimke.composeai.simulator.gms.maps;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Google Maps control panel, over the {@code maps} command: the camera and map type, in use
 * while a map view is attached.
 */
final class GmsMapsControls extends CommandControlPanel {
  private final GmsMaps engine;

  GmsMapsControls(GmsMaps engine) {
    super(GmsMapsControlsSpec.SPEC);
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

  /** The camera reads back under {@code camera}; the overlays as counts and a marker list. */
  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    JSONObject out = new JSONObject();
    JSONObject camera = described.optJSONObject("camera");
    if (camera != null) {
      for (String key : new String[] {"lat", "lng", "zoom", "tilt", "bearing"}) {
        if (camera.has(key)) out.put(key, camera.getDouble(key));
      }
    }
    JSONArray markers = described.optJSONArray("markers");
    int markerCount = markers == null ? 0 : markers.length();
    out.put(
        "overlays",
        markerCount
            + (markerCount == 1 ? " marker, " : " markers, ")
            + described.optInt("polylineCount")
            + " polylines, "
            + described.optInt("circleCount")
            + " circles");
    return out;
  }

  @Override
  public boolean isActive() {
    return engine.attachedMapViewCount() > 0;
  }
}
