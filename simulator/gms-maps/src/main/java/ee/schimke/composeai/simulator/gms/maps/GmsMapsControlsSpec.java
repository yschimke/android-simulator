package ee.schimke.composeai.simulator.gms.maps;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Google Maps control panel's controls, each named for the {@code maps} command field it sets:
 * the camera and the map type. No Android here: the panel previews describe it from this.
 */
public final class GmsMapsControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-maps",
          "Google Maps",
          70,
          Arrays.asList(
              ControlSpec.number("lat", "Latitude", -85.0511, 85.0511, 0.0001)
                  .withUnit("°")
                  .inGroup("Camera"),
              ControlSpec.number("lng", "Longitude", -180, 180, 0.0001)
                  .withUnit("°")
                  .inGroup("Camera"),
              ControlSpec.number("zoom", "Zoom", 0, 21, 0.5).inGroup("Camera"),
              ControlSpec.number("tilt", "Tilt", 0, 90, 1).withUnit("°").inGroup("Camera"),
              ControlSpec.number("bearing", "Bearing", 0, 360, 1).withUnit("°").inGroup("Camera"),
              ControlSpec.choice(
                  "mapType", "Map type", "normal", "satellite", "terrain", "hybrid", "none"),
              ControlSpec.status("overlays", "Overlays"),
              ControlSpec.action("clear", "Reset")));

  private GmsMapsControlsSpec() {}
}
