package ee.schimke.composeai.simulator.wear.surfaces;

import ee.schimke.composeai.simulator.WearSurfaces;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the watch face panel offers as the face stands: the faces, the showing face's slots, the
 * sources, its flavors and style settings, each beside the id the system UI takes for it. Its
 * {@link #signature} changes when the panel's controls would, and the panel is then rebuilt.
 */
final class WatchFaceSnapshot {
  final List<String> faceTargets = new ArrayList<>();
  final List<Integer> slotIds = new ArrayList<>();
  final List<String> sourceComponents = new ArrayList<>();
  final List<String> flavorIds = new ArrayList<>();
  final List<String> styleIds = new ArrayList<>();
  final List<List<String>> styleOptionIds = new ArrayList<>();
  final WearWatchFaceControlsSpec.Model model;
  final String signature;

  WatchFaceSnapshot() throws JSONException {
    StringBuilder print = new StringBuilder();
    List<String> faceLabels = new ArrayList<>();
    for (String target : WearSurfaces.watchFaces()) {
      faceTargets.add(target);
      faceLabels.add(target.contains("/") ? WearSurfaces.label(target) : target);
    }
    String active = WearSurfaces.watchFace();
    print.append(faceTargets).append('|').append(active).append('|');

    List<String> slotLabels = new ArrayList<>();
    List<WearSurfaces.Slot> slots = WearSurfaces.slots();
    for (int i = 0; i < slots.size(); i++) {
      WearSurfaces.Slot slot = slots.get(i);
      if (!slot.enabled) continue;
      slotIds.add(slot.id);
      slotLabels.add(active == null ? "Complication " + (i + 1) : "Slot " + slot.id);
      print.append(slot.id).append(java.util.Arrays.toString(slot.supportedTypes)).append(',');
    }
    print.append('|');

    List<String> sourceLabels = new ArrayList<>();
    for (String source : WearSurfaces.complicationSources()) {
      sourceComponents.add(source);
      sourceLabels.add(WearSurfaces.label(source));
    }
    print.append(sourceComponents).append('|');

    List<String> flavorLabels = new ArrayList<>();
    JSONObject flavors = WearSurfaces.flavors();
    JSONArray flavorList = flavors == null ? null : flavors.optJSONArray("flavors");
    for (int i = 0; flavorList != null && i < flavorList.length(); i++) {
      JSONObject flavor = flavorList.getJSONObject(i);
      flavorIds.add(flavor.getString("id"));
      flavorLabels.add(flavor.optString("displayName", flavor.getString("id")));
    }
    print.append(flavorIds).append('|');

    List<WearWatchFaceControlsSpec.Style> styles = new ArrayList<>();
    JSONArray configurations = WearSurfaces.configurations();
    for (int i = 0; i < configurations.length(); i++) {
      JSONObject setting = configurations.getJSONObject(i);
      boolean toggle = "BOOLEAN".equalsIgnoreCase(setting.optString("kind"));
      List<String> ids = new ArrayList<>();
      List<String> names = new ArrayList<>();
      JSONArray options = setting.optJSONArray("options");
      for (int j = 0; options != null && j < options.length(); j++) {
        JSONObject option = options.getJSONObject(j);
        String id = option.optString("id");
        ids.add(id);
        String name = option.optString("displayName", "");
        names.add(name.isEmpty() ? id : name);
      }
      if (!toggle && ids.isEmpty()) continue;
      String id = setting.getString("id");
      styleIds.add(id);
      styleOptionIds.add(ids);
      String label = setting.optString("displayName", "");
      styles.add(new WearWatchFaceControlsSpec.Style(label.isEmpty() ? id : label, toggle, names));
      print.append(id).append(toggle ? "?" : ids.toString()).append(',');
    }

    this.model =
        new WearWatchFaceControlsSpec.Model(
            faceLabels, slotLabels, sourceLabels, flavorLabels, styles);
    this.signature = print.toString();
  }
}
