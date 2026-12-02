package ee.schimke.composeai.simulator.gms.cast;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Cast control panel, over the {@code cast} command: the session to the receiver and its
 * playback, in use while the app listens for Cast or has a session.
 */
final class GmsCastControls extends CommandControlPanel {
  private final GmsCast engine;

  GmsCastControls(GmsCast engine) {
    super(GmsCastControlsSpec.SPEC);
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
    String session = described.optString("castStateName");
    JSONObject device = described.optJSONObject("activeDevice");
    if (device != null) session += " to " + device.optString("friendlyName");
    if (described.optBoolean("suspended")) session += " (suspended)";
    String player = described.optString("playerStateName");
    long positionMs = described.optLong("streamPositionMs");
    long durationMs = described.optLong("streamDurationMs");
    if (positionMs > 0 || durationMs > 0) {
      player += " " + clock(positionMs) + (durationMs > 0 ? " / " + clock(durationMs) : "");
    }
    String title = described.isNull("mediaTitle") ? "" : described.optString("mediaTitle");
    if (!title.isEmpty()) player += ": " + title;
    return new JSONObject().put("session", session).put("player", player);
  }

  private static String clock(long ms) {
    long seconds = ms / 1000;
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
  }

  @Override
  public boolean isActive() {
    return engine.listenerCount() > 0 || engine.isConnected();
  }
}
