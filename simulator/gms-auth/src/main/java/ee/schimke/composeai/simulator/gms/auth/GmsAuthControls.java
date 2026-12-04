package ee.schimke.composeai.simulator.gms.auth;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/** The Google sign-in control panel, over the {@code auth} command: the account and errors. */
final class GmsAuthControls extends CommandControlPanel {
  private final GmsAuth engine;

  GmsAuthControls(GmsAuth engine) {
    super(GmsAuthControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    // The full report: signed out, the short one leaves out the account the toggle signs back in.
    return engine.describe(true);
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    String account =
        described.optBoolean("signedIn")
            ? described.optString("displayName") + " <" + described.optString("email") + ">"
            : "signed out";
    String sms;
    if (!described.optBoolean("smsRetrieverActive")) {
      sms = "not listening";
    } else if (described.has("lastSmsMessage")) {
      String message = described.optString("lastSmsMessage");
      sms = "delivered: " + (message.length() > 60 ? message.substring(0, 57) + "..." : message);
    } else {
      sms = "waiting for an SMS";
    }
    StringBuilder accounts = new StringBuilder();
    org.json.JSONArray list = described.optJSONArray("accounts");
    for (int i = 0; list != null && i < list.length(); i++) {
      if (accounts.length() > 0) accounts.append(", ");
      accounts.append(list.getJSONObject(i).optString("email"));
    }
    return new JSONObject()
        .put("account", account)
        .put("sms", sms)
        .put("accounts", accounts.length() == 0 ? "none" : accounts.toString())
        // Write-only fields: an empty box, not the last value sent.
        .put("addAccount", "")
        .put("removeAccount", "");
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }
}
