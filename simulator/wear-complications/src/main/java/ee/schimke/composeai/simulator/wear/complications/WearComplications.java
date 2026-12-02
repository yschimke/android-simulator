package ee.schimke.composeai.simulator.wear.complications;

import android.content.ComponentName;
import com.google.wear.services.complications.ComplicationData;
import com.google.wear.services.complications.ComplicationText;
import ee.schimke.composeai.simulator.ComplicationSlots;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What apps pushed through the Wear SDK's {@code ComplicationsManager}: the last data per slot and
 * how many updates it had, for the {@code wearComplications} command.
 */
public final class WearComplications {

  private static final class Pushed {
    final ComponentName source;
    final ComplicationData data;
    final int count;
    final long atMillis;

    Pushed(ComponentName source, ComplicationData data, int count, long atMillis) {
      this.source = source;
      this.data = data;
      this.count = count;
      this.atMillis = atMillis;
    }
  }

  private static final Map<Integer, Pushed> PUSHED = new TreeMap<>();

  private WearComplications() {}

  /** Records an app's update for slot {@code id}. */
  public static synchronized void recordUpdate(
      int id, ComponentName source, ComplicationData data) {
    Pushed before = PUSHED.get(id);
    int count = before != null && before.source.equals(source) ? before.count + 1 : 1;
    PUSHED.put(id, new Pushed(source, data, count, System.currentTimeMillis()));
  }

  static synchronized void reset() {
    PUSHED.clear();
  }

  /** The active slots and the last update per slot ({@code active}, {@code updates}). */
  static synchronized JSONObject status() throws JSONException {
    JSONArray active = new JSONArray();
    for (ComplicationSlots.Slot slot : ComplicationSlots.active()) {
      active.put(
          new JSONObject()
              .put("id", slot.id)
              .put("component", slot.component.flattenToShortString())
              .put("type", slot.type));
    }
    JSONArray updates = new JSONArray();
    for (Map.Entry<Integer, Pushed> e : PUSHED.entrySet()) {
      Pushed p = e.getValue();
      updates.put(
          new JSONObject()
              .put("id", e.getKey())
              .put("component", p.source.flattenToShortString())
              .put("type", p.data.getType())
              .put("count", p.count)
              .put("atMillis", p.atMillis)
              .put("fields", fields(p.data)));
    }
    return new JSONObject().put("active", active).put("updates", updates);
  }

  /** The fields the app set; texts by their summary, numbers as numbers, others by type name. */
  static JSONObject fields(ComplicationData data) throws JSONException {
    JSONObject out = new JSONObject();
    for (Map.Entry<String, Object> f : data.fields().entrySet()) {
      Object v = f.getValue();
      if (v instanceof ComplicationText) {
        out.put(f.getKey(), ((ComplicationText) v).summary());
      } else if (v instanceof Number || v instanceof Boolean || v instanceof String) {
        out.put(f.getKey(), v);
      } else if (v != null) {
        out.put(f.getKey(), v.getClass().getSimpleName());
      }
    }
    return out;
  }
}
