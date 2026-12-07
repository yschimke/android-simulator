package ee.schimke.composeai.simulator.car;

import ee.schimke.composeai.simulator.Displays;
import ee.schimke.composeai.simulator.SimulatorHooks;
import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Car control panel: its Touchscreen toggle turns the car's touchscreen off for a car driven by
 * a rotary controller alone, where the app's windows leave touch mode and show their first item
 * focused, and back on; and its rotary controller presses the keys a car's controller sends.
 *
 * <p>Nudging moves the focus as the D-pad keys do, pushing selects ({@code DPAD_CENTER}) and Back
 * goes back. Turning moves the focus to the next or previous item, which is what Android
 * Automotive's rotary service makes of a turn; here it is Tab and Shift+Tab, as the simulator has no
 * rotary service.
 */
final class CarControls extends CommandControlPanel {

  private volatile String lastKey = "";

  CarControls() {
    super(CarControlsSpec.SPEC);
  }

  /** The panel's own document, laid out like the controller (`CarPanel`), captured at build time. */
  @Override
  public byte[] document() {
    return ControlPanel.bundledDocument(CarControls.class, CarControlsSpec.SPEC.id);
  }

  @Override
  protected JSONObject describe() throws Exception {
    return new JSONObject().put("touchscreen", Displays.carTouchscreen());
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    if (payload.has("touchscreen")) Displays.setCarTouchscreen(payload.getBoolean("touchscreen"));
    String action = payload.optString("action", null);
    if (action != null) press(action);
  }

  private void press(String action) throws Exception {
    JSONObject key = new JSONObject().put("cmd", "key");
    switch (action) {
      case "nudgeUp":
        key.put("key", "DPAD_UP");
        break;
      case "nudgeDown":
        key.put("key", "DPAD_DOWN");
        break;
      case "nudgeLeft":
        key.put("key", "DPAD_LEFT");
        break;
      case "nudgeRight":
        key.put("key", "DPAD_RIGHT");
        break;
      case "select":
        key.put("key", "DPAD_CENTER");
        break;
      case "rotateRight":
        key.put("key", "TAB");
        break;
      case "rotateLeft":
        key.put("key", "TAB").put("meta", "shift");
        break;
      case "back":
        key.put("key", "BACK");
        break;
      default:
        return;
    }
    JSONObject result = new JSONObject(SimulatorHooks.command(key.toString()));
    if (!result.optBoolean("ok")) {
      throw new IllegalStateException(action + ": " + result.optString("error"));
    }
    ControlSpec control = CarControlsSpec.SPEC.control(action);
    lastKey = control != null ? control.label() : action;
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    return new JSONObject()
        .put(
            "input",
            described.optBoolean("touchscreen", true)
                ? "touchscreen, in touch mode"
                : "rotary only, first item focused")
        .put("lastKey", lastKey.isEmpty() ? "none yet" : lastKey);
  }

  /** Shown whenever the car is: it is the device being simulated. */
  @Override
  public boolean isActive() {
    return true;
  }
}
