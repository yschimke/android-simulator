package ee.schimke.composeai.simulator.gms.location;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The fused location control panel's controls, each named for the {@code gmsLocation} command
 * field it sets. The fix itself is the built-in location panel's. No Android here: the panel
 * previews describe it from this.
 */
public final class GmsLocationControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "fused-location",
          "Fused location",
          15,
          Arrays.asList(
              ControlSpec.toggle("available", "Location available"),
              ControlSpec.toggle("settingsEnabled", "Location settings on"),
              ControlSpec.choice(
                      "activity",
                      "Activity",
                      "STILL",
                      "ON_FOOT",
                      "WALKING",
                      "RUNNING",
                      "ON_BICYCLE",
                      "IN_VEHICLE",
                      "TILTING",
                      "UNKNOWN")
                  .inGroup("Activity recognition"),
              ControlSpec.integer("confidence", "Confidence", 0, 100)
                  .withUnit("%")
                  .inGroup("Activity recognition"),
              ControlSpec.status("requests", "Location requests"),
              ControlSpec.status("geofenceList", "Geofences"),
              ControlSpec.action("clear", "Reset")));

  private GmsLocationControlsSpec() {}
}
