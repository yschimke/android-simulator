package ee.schimke.composeai.simulator.xr;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Android XR control panel: toggles Home / Full Space, adjusts the 3D orbit viewpoint and
 * passthrough opacity, and reports live spatial panels and ARCore room anchors.
 */
final class XrControls extends CommandControlPanel {
  private final XrCore core;

  XrControls(XrCore core) {
    super(XrControlsSpec.SPEC);
    this.core = core;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return core.describe();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    core.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    boolean active = described.optBoolean("sessionActive", false);
    String space = described.optString("space", "home");
    int visible = described.optInt("visiblePanels", 0);
    int planes = described.optInt("planes", 0);
    int anchors = described.optInt("anchors", 0);
    int persisted = described.optInt("persistedAnchors", 0);
    String focus = described.optString("focus", "none");

    String sessionText =
        active
            ? ("full".equals(space) ? "Full Space active" : "Home Space active")
            : "No XR session yet";
    String panelText =
        visible
            + (visible == 1 ? " visible panel" : " visible panels")
            + (!"none".equals(focus) ? " (focus: " + focus + ")" : "");
    String perceptionText =
        String.format(
            Locale.ROOT, "%d planes, %d anchors (%d persisted)", planes, anchors, persisted);

    return new JSONObject()
        .put("session", sessionText)
        .put("panels", panelText)
        .put("perception", perceptionText);
  }

  @Override
  public boolean isActive() {
    return true;
  }
}
