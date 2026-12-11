package ee.schimke.composeai.simulator.wear.surfaces;

import ee.schimke.composeai.simulator.WearSurfaces;
import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The watch face panel: which face shows ({@code watchface op:set / unset}), the complication data
 * source on each of its slots ({@code op:complication / uncomplication}), and its flavors and
 * style settings ({@code op:config}). Built from a {@link WatchFaceSnapshot}; {@link
 * WearWatchFacePlugin} registers a new one when the face's slots or options change. In use while
 * the app's face shows or a complication is bound, which by default the app's sources are.
 */
final class WearWatchFaceControls implements ControlPanel {
  final WatchFaceSnapshot snapshot;
  private final ControlPanelSpec spec;

  WearWatchFaceControls(WatchFaceSnapshot snapshot) {
    this.snapshot = snapshot;
    this.spec = WearWatchFaceControlsSpec.spec(snapshot.model);
  }

  @Override
  public String id() {
    return spec.id;
  }

  @Override
  public String title() {
    return spec.title;
  }

  @Override
  public int order() {
    return spec.order;
  }

  @Override
  public boolean isFeatured() {
    return spec.featured;
  }

  @Override
  public List<ControlSpec> controls() {
    return spec.controls;
  }

  @Override
  public JSONObject values() {
    JSONObject out = new JSONObject();
    try {
      WearWatchFaceControlsSpec.Model model = snapshot.model;
      List<String> faceOptions = model.faceOptions();
      String active = WearSurfaces.watchFace();
      int face = active == null ? 0 : snapshot.faceTargets.indexOf(active) + 1;
      String faceLabel = active == null ? WearWatchFaceControlsSpec.BUILT_IN : null;
      if (face > 0 || active == null) {
        faceLabel = faceOptions.get(face);
        out.put(WearWatchFaceControlsSpec.FACE, faceLabel);
      }

      List<String> sourceOptions = model.sourceOptions();
      int filled = 0;
      List<WearSurfaces.Slot> slots = WearSurfaces.slots();
      for (int i = 0; i < snapshot.slotIds.size(); i++) {
        String source = null;
        for (WearSurfaces.Slot slot : slots) {
          if (slot.id == snapshot.slotIds.get(i)) source = slot.source;
        }
        int option = source == null ? 0 : snapshot.sourceComponents.indexOf(source) + 1;
        if (source != null) filled++;
        if (option > 0 || source == null) {
          out.put(WearWatchFaceControlsSpec.slotKey(i), sourceOptions.get(option));
        }
      }
      out.put(
          WearWatchFaceControlsSpec.SUMMARY,
          Labels.clip(
              (faceLabel != null ? faceLabel : Labels.simpleName(active))
                  + ", "
                  + filled
                  + " of "
                  + snapshot.slotIds.size()
                  + " complications"));

      if (!snapshot.flavorIds.isEmpty()) {
        JSONObject flavors = WearSurfaces.flavors();
        String flavor = flavors == null ? null : flavors.optString("active", null);
        int index = flavor == null ? -1 : snapshot.flavorIds.indexOf(flavor);
        if (index >= 0) out.put(WearWatchFaceControlsSpec.FLAVOR, model.flavors.get(index));
      }

      JSONArray configurations = WearSurfaces.configurations();
      for (int i = 0; i < snapshot.styleIds.size(); i++) {
        JSONObject setting = find(configurations, snapshot.styleIds.get(i));
        if (setting == null) continue;
        String value = setting.optString("value", setting.optString("defaultValue", ""));
        if (model.styles.get(i).toggle) {
          out.put(
              WearWatchFaceControlsSpec.styleKey(i),
              "true".equalsIgnoreCase(value) || "1".equals(value));
          continue;
        }
        int option = snapshot.styleOptionIds.get(i).indexOf(value);
        if (option < 0) option = model.styles.get(i).options.indexOf(value);
        if (option >= 0) {
          out.put(WearWatchFaceControlsSpec.styleKey(i), model.styleOptions(i).get(option));
        }
      }
    } catch (JSONException | RuntimeException e) {
      // The system UI is going away with the session: what was read stands.
    }
    return out;
  }

  @Override
  public boolean isActive() {
    if (WearSurfaces.watchFace() != null) return true;
    for (WearSurfaces.Slot slot : WearSurfaces.slots()) if (slot.source != null) return true;
    return false;
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    WearWatchFaceControlsSpec.Model model = snapshot.model;
    if (values.has(WearWatchFaceControlsSpec.FACE)) {
      int face = model.faceOptions().indexOf(values.getString(WearWatchFaceControlsSpec.FACE));
      String target = face <= 0 ? null : snapshot.faceTargets.get(face - 1);
      String active = WearSurfaces.watchFace();
      if (target == null ? active != null : !target.equals(active)) {
        WearSurfaces.setWatchFace(target);
        // The new face's slots and options are not this panel's: the plugin rebuilds it.
        return;
      }
    }
    List<String> sourceOptions = model.sourceOptions();
    for (int i = 0; i < snapshot.slotIds.size(); i++) {
      String key = WearWatchFaceControlsSpec.slotKey(i);
      if (!values.has(key)) continue;
      int option = sourceOptions.indexOf(values.getString(key));
      WearSurfaces.setComplication(
          snapshot.slotIds.get(i), option <= 0 ? null : snapshot.sourceComponents.get(option - 1));
    }
    if (values.has(WearWatchFaceControlsSpec.FLAVOR)) {
      int index = model.flavors.indexOf(values.getString(WearWatchFaceControlsSpec.FLAVOR));
      if (index >= 0) WearSurfaces.setFlavor(snapshot.flavorIds.get(index));
    }
    for (int i = 0; i < snapshot.styleIds.size(); i++) {
      String key = WearWatchFaceControlsSpec.styleKey(i);
      if (!values.has(key)) continue;
      String value;
      if (model.styles.get(i).toggle) {
        value = String.valueOf(values.getBoolean(key));
      } else {
        int option = model.styleOptions(i).indexOf(values.getString(key));
        if (option < 0) continue;
        value = snapshot.styleOptionIds.get(i).get(option);
      }
      WearSurfaces.setConfiguration(snapshot.styleIds.get(i), value);
    }
    if (values.optBoolean(WearWatchFaceControlsSpec.SHOW)) WearSurfaces.showWatchFace();
  }

  private static JSONObject find(JSONArray configurations, String id) throws JSONException {
    for (int i = 0; i < configurations.length(); i++) {
      JSONObject setting = configurations.getJSONObject(i);
      if (id.equals(setting.optString("id"))) return setting;
    }
    return null;
  }
}
