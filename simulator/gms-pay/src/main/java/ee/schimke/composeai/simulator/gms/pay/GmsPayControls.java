package ee.schimke.composeai.simulator.gms.pay;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/** The Google Pay control panel, over the {@code pay} command: what a payment or pass save does. */
final class GmsPayControls extends CommandControlPanel {
  private final GmsPay engine;

  GmsPayControls(GmsPay engine) {
    super(GmsPayControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.describe();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    return new JSONObject().put("passes", String.valueOf(described.optInt("savedPassesCount")));
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }
}
