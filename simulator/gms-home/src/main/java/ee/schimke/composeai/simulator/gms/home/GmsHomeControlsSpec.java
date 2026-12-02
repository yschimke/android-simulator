package ee.schimke.composeai.simulator.gms.home;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Google Home control panel's controls, each named for the {@code gmsHome} command field or
 * action it sets. No Android here: the panel previews describe it from this.
 */
public final class GmsHomeControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-home",
          "Google Home",
          55,
          Arrays.asList(
              ControlSpec.choice(
                  "commissionOutcome", "Next commissioning", "ok", "canceled", "error"),
              ControlSpec.status("devices", "Devices"),
              ControlSpec.status("shares", "Shares"),
              ControlSpec.status("thread", "Preferred Thread network"),
              ControlSpec.action("addDevice", "Add a device"),
              ControlSpec.action("clearThreadCredentials", "Forget Thread networks"),
              ControlSpec.action("clear", "Reset")));

  private GmsHomeControlsSpec() {}
}
