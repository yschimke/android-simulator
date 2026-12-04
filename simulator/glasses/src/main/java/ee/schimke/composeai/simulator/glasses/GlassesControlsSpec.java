package ee.schimke.composeai.simulator.glasses;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Glasses control panel's controls: the AI glasses' touchpad, D-pad and camera button, played
 * on the glasses' display, and the glasses' state Glasses Core reports to the app, each named for
 * the {@code glasses} command field it sets. No Android here: the panel previews describe it from
 * this.
 */
public final class GlassesControlsSpec {
  private static final String TOUCHPAD = "Touchpad";
  private static final String DPAD = "D-pad";
  private static final String GLASSES = "Glasses";

  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "glasses",
          "AI glasses",
          12,
          Arrays.asList(
              ControlSpec.status("display", "Display"),
              ControlSpec.action("swipe_backward", "◀ Swipe back").inGroup(TOUCHPAD),
              ControlSpec.action("tap", "Tap").inGroup(TOUCHPAD),
              ControlSpec.action("swipe_forward", "Swipe forward ▶").inGroup(TOUCHPAD),
              ControlSpec.action("swipe_up", "▲ Swipe up").inGroup(TOUCHPAD),
              ControlSpec.action("swipe_down", "▼ Swipe down").inGroup(TOUCHPAD),
              ControlSpec.action("dpad_up", "▲").inGroup(DPAD),
              ControlSpec.action("dpad_left", "◀").inGroup(DPAD),
              ControlSpec.action("dpad_center", "●").inGroup(DPAD),
              ControlSpec.action("dpad_right", "▶").inGroup(DPAD),
              ControlSpec.action("dpad_down", "▼").inGroup(DPAD),
              ControlSpec.action("back", "Back").inGroup(DPAD),
              ControlSpec.action("camera", "Camera button").inGroup(GLASSES),
              ControlSpec.toggle("active", "Worn (active)").inGroup(GLASSES),
              ControlSpec.toggle("visualsOn", "Display on").inGroup(GLASSES),
              ControlSpec.toggle("audioOn", "Audio on").inGroup(GLASSES),
              ControlSpec.integer("batteryLevel", "Battery", 0, 100).withUnit("%").inGroup(GLASSES),
              ControlSpec.toggle("charging", "Charging").inGroup(GLASSES),
              ControlSpec.status("app", "App connection"),
              ControlSpec.status("lastInput", "Last input")));

  private GlassesControlsSpec() {}
}
