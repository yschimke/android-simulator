package ee.schimke.composeai.simulator.healthconnect;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Health Connect control panel's controls, each named for the {@code healthConnect} command
 * field or action it sets. No Android here: the panel previews describe it from this.
 */
public final class HealthConnectControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "health-connect",
          "Health Connect",
          80,
          Arrays.asList(
              ControlSpec.choice(
                  "sdkStatus", "SDK status", "AVAILABLE", "UNAVAILABLE", "UPDATE_REQUIRED"),
              ControlSpec.status("permissions", "Granted permissions"),
              ControlSpec.status("records", "Records"),
              ControlSpec.status("changes", "Change log"),
              ControlSpec.action("revokeAllPermissions", "Revoke all permissions"),
              ControlSpec.action("clear", "Reset")));

  private HealthConnectControlsSpec() {}
}
