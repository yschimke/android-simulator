package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The built-in {@code whs} control panel: the watch's heart rate and daily totals, as the {@code
 * health} command sets them. Changing a value goes the same way as that command: data providers,
 * {@code SensorManager} heart-rate and step-counter listeners, and Health Services' passive,
 * measure and exercise clients all see it. Active while the app holds a Health Services
 * registration ({@link WearHealthServices#inUse()}).
 */
final class HealthControls implements ControlPanel {

  private static final List<ControlSpec> CONTROLS =
      Arrays.asList(
          ControlSpec.integer("heartRate", "Heart rate", 30, 220).withUnit("bpm"),
          ControlSpec.integer("steps", "Steps today", 0, 100_000),
          ControlSpec.number("distanceMeters", "Distance today", 0, 100_000, 10).withUnit("m"),
          ControlSpec.number("calories", "Calories today", 0, 10_000, 1).withUnit("kcal"),
          ControlSpec.number("floors", "Floors today", 0, 500, 1));

  @Override
  public String id() {
    return "whs";
  }

  @Override
  public String title() {
    return "Health Services";
  }

  @Override
  public int order() {
    return 20;
  }

  @Override
  public List<ControlSpec> controls() {
    return CONTROLS;
  }

  @Override
  public JSONObject values() {
    WatchState state = WatchState.current();
    JSONObject out = new JSONObject();
    if (state == null) return out;
    try {
      return out.put("heartRate", Math.round(state.heartRate()))
          .put("steps", state.steps())
          .put("distanceMeters", (double) state.distanceMeters())
          .put("calories", (double) state.calories())
          .put("floors", (double) state.floors());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public boolean isActive() {
    WearHealthServices whs = WearHealthServices.current();
    return whs != null && whs.inUse();
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    WatchState state = WatchState.current();
    SystemData data = state == null ? null : state.systemData();
    if (data == null) throw new IllegalStateException("this device has no health data");
    // The control keys are the `health` command's own.
    data.command(values);
  }
}
