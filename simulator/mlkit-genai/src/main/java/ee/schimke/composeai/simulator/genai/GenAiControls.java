package ee.schimke.composeai.simulator.genai;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/** The on-device model control panel, over the {@code genai} command. */
final class GenAiControls extends CommandControlPanel {
  private final OnDeviceModel engine;

  GenAiControls(OnDeviceModel engine) {
    super(GenAiControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.stateJson();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    return new JSONObject()
        .put("pendingCount", String.valueOf(described.optInt("pending")))
        .put("requestCount", String.valueOf(described.optInt("requests")));
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }
}
