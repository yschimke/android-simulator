package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Restore Credentials control panel, over the {@code restoreCredential} command: the
 * asset-links mode, the restore keys held and the last call, in use once a key exists or the app
 * has called the client. Its Reset is the command's {@code clear}, which deletes the app's key.
 */
final class RestoreCredentialControls extends CommandControlPanel {
  private static final int MAX_LINE = 80;

  private final RestoreCredentialSim engine;

  RestoreCredentialControls(RestoreCredentialSim engine) {
    super(RestoreCredentialControlsSpec.SPEC);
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
    JSONObject packages = described.optJSONObject("packages");
    StringBuilder credentials = new StringBuilder();
    int count = packages == null ? 0 : packages.length();
    credentials.append(count);
    if (packages != null) {
      String sep = ": ";
      for (Iterator<String> it = packages.keys(); it.hasNext(); ) {
        JSONObject key = packages.optJSONObject(it.next());
        if (key == null) continue;
        credentials.append(sep).append(key.optString("rpId", "?"));
        sep = ", ";
      }
    }

    JSONArray history = described.optJSONArray("history");
    String lastCall = "none";
    if (history != null && history.length() > 0) {
      JSONObject last = history.getJSONObject(history.length() - 1);
      String op = last.optString("op");
      lastCall =
          "assetLinks".equals(op)
              ? "asset links " + last.optString("rpId") + ": " + last.optString("reason")
              : op + " " + last.optString("package") + ": " + last.optString("outcome");
    }
    return new JSONObject()
        .put("credentials", clip(credentials.toString()))
        .put("lastCall", clip(lastCall));
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }

  private static String clip(String line) {
    return line.length() <= MAX_LINE ? line : line.substring(0, MAX_LINE - 3) + "...";
  }
}
