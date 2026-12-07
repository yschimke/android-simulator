package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Iterator;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The built-in {@code tv-remote} control panel, on a TV launch: each button presses its key as the
 * {@code key} command does (the D-pad moves and selects the focus, Back, Home, play/pause), so a
 * person drives a TV app from the panel as from a remote.
 */
final class TvRemoteControls implements ControlPanel {

  private static final ControlPanelSpec PANEL = BuiltInControlPanels.TV_REMOTE;

  private volatile String lastKey = "";

  @Override
  public String id() {
    return PANEL.id;
  }

  @Override
  public String title() {
    return PANEL.title;
  }

  @Override
  public int order() {
    return PANEL.order;
  }

  @Override
  public List<ControlSpec> controls() {
    return PANEL.controls;
  }

  /** The panel's own document, laid out like a remote (`TvRemotePanel`), captured at build time. */
  @Override
  public byte[] document() {
    return ControlPanel.bundledDocument(TvRemoteControls.class, PANEL.id);
  }

  @Override
  public JSONObject values() {
    try {
      return new JSONObject().put("lastKey", lastKey.isEmpty() ? "none yet" : lastKey);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Shown whenever the TV is: the remote is how a person drives it. */
  @Override
  public boolean isActive() {
    return true;
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    Iterator<String> keys = values.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      ControlSpec control = PANEL.control(key);
      if (control == null || control.type() != ControlSpec.Type.ACTION) continue;
      JSONObject result =
          new JSONObject(
              SimulatorHooks.command(new JSONObject().put("cmd", "key").put("key", key).toString()));
      if (!result.optBoolean("ok")) {
        throw new IllegalStateException("key " + key + ": " + result.optString("error"));
      }
      lastKey = control.label();
    }
  }
}
