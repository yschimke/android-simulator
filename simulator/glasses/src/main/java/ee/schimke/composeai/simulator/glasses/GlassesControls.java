package ee.schimke.composeai.simulator.glasses;

import ee.schimke.composeai.simulator.GlassesCore;
import ee.schimke.composeai.simulator.SimulatorHooks;
import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The AI glasses control panel: its touchpad and D-pad play on the glasses' display as the {@code
 * touchpad} and {@code key} commands do, and the rest is the {@code glasses} command: the camera
 * button and the state Glasses Core reports to the app.
 */
final class GlassesControls extends CommandControlPanel {
  private final GlassesCore core;
  private volatile String lastInput = "";

  GlassesControls(GlassesCore core) {
    super(GlassesControlsSpec.SPEC);
    this.core = core;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return core.describe();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    String action = payload.optString("action", "");
    if (action.startsWith("swipe_") || action.equals("tap")) {
      run(new JSONObject().put("cmd", "touchpad").put("gesture", action));
    } else if (action.startsWith("dpad_") || action.equals("back")) {
      JSONObject key = new JSONObject().put("cmd", "key").put("key", action.toUpperCase(Locale.ROOT));
      int display = GlassesPlugin.glassesDisplay();
      if (display >= 0) key.put("display", display);
      run(key);
    } else {
      core.command(payload);
      return;
    }
    lastInput = action;
  }

  /** Runs a control-channel command in this simulator, as a test's would be. */
  private static void run(JSONObject command) throws JSONException {
    JSONObject result = new JSONObject(SimulatorHooks.command(command.toString()));
    if (!result.optBoolean("ok")) {
      throw new IllegalStateException(command.getString("cmd") + ": " + result.optString("error"));
    }
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    int display = described.optInt("display", -1);
    JSONObject listeners = described.optJSONObject("listeners");
    String app =
        core.inUse()
            ? "connected"
                + (listeners != null
                    ? String.format(
                        Locale.ROOT,
                        " (battery %d, state %d, input %d, engagement %d)",
                        listeners.optInt("battery"),
                        listeners.optInt("deviceState"),
                        listeners.optInt("input"),
                        listeners.optInt("engagement"))
                    : "")
            : "not connected";
    String coreInput = described.optString("lastInput", "");
    return new JSONObject()
        .put(
            "display",
            display >= 0
                ? "display " + display + ", 450×394"
                : GlassesPlugin.glassesDisplay() == 0 ? "the glasses' own (display 0)" : "none")
        .put("app", app)
        .put("lastInput", lastInput.isEmpty() ? coreInput : lastInput);
  }

  /** Shown whenever the glasses are: they are the device being simulated. */
  @Override
  public boolean isActive() {
    return true;
  }
}
