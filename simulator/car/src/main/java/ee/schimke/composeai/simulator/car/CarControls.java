package ee.schimke.composeai.simulator.car;

import ee.schimke.composeai.simulator.Displays;
import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Car control panel: its Touchscreen toggle turns the car's touchscreen off for a car driven by
 * a rotary controller alone, where the app's windows leave touch mode and show their first item
 * focused, and back on.
 */
final class CarControls extends CommandControlPanel {

  CarControls() {
    super(CarControlsSpec.SPEC);
  }

  @Override
  protected JSONObject describe() throws Exception {
    return new JSONObject().put("touchscreen", Displays.carTouchscreen());
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    if (payload.has("touchscreen")) Displays.setCarTouchscreen(payload.getBoolean("touchscreen"));
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    return new JSONObject()
        .put(
            "input",
            described.optBoolean("touchscreen", true)
                ? "touchscreen, in touch mode"
                : "rotary only, first item focused");
  }

  /** Shown whenever the car is: it is the device being simulated. */
  @Override
  public boolean isActive() {
    return true;
  }
}
