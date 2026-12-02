package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Install Referrer control panel, over the {@code referrer} command: the referrer details the
 * app reads and how its connection ends, in use once the app has built a referrer client.
 */
final class InstallReferrerControls extends CommandControlPanel {
  private final InstallReferrerSim engine;

  InstallReferrerControls(InstallReferrerSim engine) {
    super(InstallReferrerControlsSpec.SPEC);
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

  /** {@code responseCode} reads back as a number; the choice shows its name, when it has one. */
  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    JSONObject out = new JSONObject();
    String name = responseCodeName(described.optInt("responseCode"));
    if (name != null) out.put("responseCode", name);
    return out;
  }

  @Override
  public JSONObject values() {
    JSONObject values = super.values();
    // A numeric code with no name is not one of the choice's options: leave it unknown.
    if (values.opt("responseCode") instanceof Number) values.remove("responseCode");
    return values;
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }

  private static String responseCodeName(int code) {
    switch (code) {
      case InstallReferrerSim.RESPONSE_OK:
        return "ok";
      case InstallReferrerSim.RESPONSE_FEATURE_NOT_SUPPORTED:
        return "feature_not_supported";
      case InstallReferrerSim.RESPONSE_SERVICE_UNAVAILABLE:
        return "service_unavailable";
      case InstallReferrerSim.RESPONSE_DEVELOPER_ERROR:
        return "developer_error";
      case InstallReferrerSim.RESPONSE_SERVICE_DISCONNECTED:
        return "service_disconnected";
      case InstallReferrerSim.RESPONSE_PERMISSION_ERROR:
        return "permission_error";
      default:
        return null;
    }
  }
}
