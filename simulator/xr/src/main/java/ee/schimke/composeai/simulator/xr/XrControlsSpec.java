package ee.schimke.composeai.simulator.xr;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * Control panel spec for Android XR: space mode toggle (Home / Full Space), 3D viewer camera
 * controls (yaw, pitch, distance, room guides, reset), passthrough dimming, and live spatial
 * scene status. Pure Java with no Android dependencies so panel previews load it directly.
 */
public final class XrControlsSpec {
  private static final String SPACE = "Space";
  private static final String CAMERA = "Viewpoint";

  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "xr",
          "Android XR",
          13,
          Arrays.asList(
              ControlSpec.choice("space", "Space mode", "home", "full").inGroup(SPACE),
              ControlSpec.number("passthroughOpacity", "Passthrough", 0.0, 1.0, 0.05).inGroup(SPACE),
              ControlSpec.toggle("roomGuides", "Room guides").inGroup(SPACE),
              ControlSpec.integer("yaw", "Camera yaw", -180, 180).withUnit("°").inGroup(CAMERA),
              ControlSpec.integer("pitch", "Camera pitch", -60, 60).withUnit("°").inGroup(CAMERA),
              ControlSpec.number("distance", "Camera distance", 0.5, 4.0, 0.1)
                  .withUnit("m")
                  .inGroup(CAMERA),
              ControlSpec.action("reset", "Reset camera").inGroup(CAMERA),
              ControlSpec.status("session", "XR session"),
              ControlSpec.status("panels", "Spatial panels"),
              ControlSpec.status("perception", "ARCore room")));

  private XrControlsSpec() {}
}
