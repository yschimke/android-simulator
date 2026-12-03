package ee.schimke.composeai.simulator.play.core;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Play updates and review control panel, over the {@code playCore} command: the update on
 * offer, how its flow and install go, and what a review request does.
 */
final class PlayCoreControls extends CommandControlPanel {
  private final PlayCore engine;

  PlayCoreControls(PlayCore engine) {
    super(PlayCoreControlsSpec.SPEC);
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
    int availability = described.optInt("updateAvailability");
    long done = described.optLong("bytesDownloaded");
    long total = described.optLong("totalBytesToDownload");
    String download =
        total > 0
            ? String.format("%,d / %,d bytes (%d%%)", done, total, done * 100 / total)
            : String.format("%,d bytes", done);
    return new JSONObject()
        .put(
            "updateAvailable",
            availability == PlayCore.UPDATE_AVAILABLE
                || availability == PlayCore.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS)
        .put("installStatus", installStatusName(described.optInt("installStatus")))
        .put("download", download)
        .put("reviews", String.valueOf(described.optInt("reviewPromptCount")));
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }

  /** The install status's name, as the command takes it. */
  private static String installStatusName(int status) {
    switch (status) {
      case PlayCore.INSTALL_STATUS_PENDING:
        return "pending";
      case PlayCore.INSTALL_STATUS_DOWNLOADING:
        return "downloading";
      case PlayCore.INSTALL_STATUS_DOWNLOADED:
        return "downloaded";
      case PlayCore.INSTALL_STATUS_INSTALLING:
        return "installing";
      case PlayCore.INSTALL_STATUS_INSTALLED:
        return "installed";
      case PlayCore.INSTALL_STATUS_FAILED:
        return "failed";
      case PlayCore.INSTALL_STATUS_CANCELED:
        return "canceled";
      default:
        return "unknown";
    }
  }
}
