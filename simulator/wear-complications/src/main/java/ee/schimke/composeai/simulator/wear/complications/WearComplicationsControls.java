package ee.schimke.composeai.simulator.wear.complications;

import ee.schimke.composeai.simulator.ComplicationSlots;
import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The complications panel, over the read-only {@code wearComplications} command: the active slots
 * and the apps' pushes to them, in use while the watch face host has a slot bound.
 */
final class WearComplicationsControls extends CommandControlPanel {
  private static final int MAX_LINE = 80;

  WearComplicationsControls() {
    super(WearComplicationsControlsSpec.SPEC);
  }

  @Override
  protected JSONObject describe() throws Exception {
    return WearComplications.status();
  }

  @Override
  protected void command(JSONObject payload) {
    throw new IllegalArgumentException("the complications panel has nothing to set");
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    JSONArray active = described.optJSONArray("active");
    StringBuilder slots = new StringBuilder();
    int slotCount = active == null ? 0 : active.length();
    slots.append(slotCount);
    for (int i = 0; i < slotCount; i++) {
      JSONObject slot = active.getJSONObject(i);
      slots
          .append(i == 0 ? ": " : ", ")
          .append(slot.optInt("id"))
          .append(' ')
          .append(shortName(slot.optString("component")))
          .append(" type ")
          .append(slot.optInt("type"));
    }

    JSONArray updates = described.optJSONArray("updates");
    int total = 0;
    JSONObject last = null;
    for (int i = 0; updates != null && i < updates.length(); i++) {
      JSONObject update = updates.getJSONObject(i);
      total += update.optInt("count");
      if (last == null || update.optLong("atMillis") >= last.optLong("atMillis")) last = update;
    }
    int slotsPushed = updates == null ? 0 : updates.length();
    String lastPush =
        last == null
            ? "none"
            : "slot "
                + last.optInt("id")
                + " type "
                + last.optInt("type")
                + " from "
                + shortName(last.optString("component"));

    return new JSONObject()
        .put("slots", clip(slots.toString()))
        .put("pushes", total + " to " + slotsPushed + (slotsPushed == 1 ? " slot" : " slots"))
        .put("lastPush", clip(lastPush));
  }

  @Override
  public boolean isActive() {
    return !ComplicationSlots.active().isEmpty();
  }

  /** {@code pkg/.Source} as {@code Source}: the line has room for the class, not the package. */
  private static String shortName(String component) {
    int cut = Math.max(component.lastIndexOf('/'), component.lastIndexOf('.'));
    return cut >= 0 && cut < component.length() - 1 ? component.substring(cut + 1) : component;
  }

  private static String clip(String line) {
    return line.length() <= MAX_LINE ? line : line.substring(0, MAX_LINE - 3) + "...";
  }
}
