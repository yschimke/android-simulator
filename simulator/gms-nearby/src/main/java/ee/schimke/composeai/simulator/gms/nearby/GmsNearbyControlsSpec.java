package ee.schimke.composeai.simulator.gms.nearby;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Nearby Connections control panel's controls: what the app advertises and discovers, the
 * endpoints, and the {@code nearby} command's actions on the oldest pending or open connection. No
 * Android here: the panel previews describe it from this.
 */
public final class GmsNearbyControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-nearby",
          "Nearby Connections",
          60,
          Arrays.asList(
              ControlSpec.status("advertising", "Advertising"),
              ControlSpec.status("discovering", "Discovering"),
              ControlSpec.status("discovered", "Discovered"),
              ControlSpec.status("pending", "Pending"),
              ControlSpec.status("connected", "Connected"),
              ControlSpec.action("accept", "Accept pending"),
              ControlSpec.action("reject", "Reject pending"),
              ControlSpec.action("disconnect", "Disconnect"),
              ControlSpec.action("clear", "Reset")));

  private GmsNearbyControlsSpec() {}
}
