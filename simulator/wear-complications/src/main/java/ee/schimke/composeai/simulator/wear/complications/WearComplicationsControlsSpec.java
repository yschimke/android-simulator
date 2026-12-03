package ee.schimke.composeai.simulator.wear.complications;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Wear SDK complications panel's controls: read-only lines from the {@code wearComplications}
 * command, the watch's active slots and what apps pushed to them. No Android here: the panel
 * previews describe it from this.
 */
public final class WearComplicationsControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "wear-complications",
          "Complications",
          25,
          Arrays.asList(
              ControlSpec.status("slots", "Active slots"),
              ControlSpec.status("pushes", "Pushes"),
              ControlSpec.status("lastPush", "Last push")));

  private WearComplicationsControlsSpec() {}
}
