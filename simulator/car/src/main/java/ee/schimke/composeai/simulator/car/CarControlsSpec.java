package ee.schimke.composeai.simulator.car;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Car control panel's controls: whether the car's display is a touchscreen, or a car driven by
 * a rotary controller alone, where nothing is in touch mode and the first item shows focused; and
 * the rotary controller's buttons (nudge four ways, push to select, turn either way, Back) with the
 * last one pressed. No Android here: the panel previews describe it from this.
 */
public final class CarControlsSpec {

  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "car",
          "Car",
          11,
          Arrays.asList(
              ControlSpec.toggle("touchscreen", "Touchscreen"),
              ControlSpec.status("input", "Input"),
              ControlSpec.action("nudgeUp", "Nudge ▲").inGroup("Controller"),
              ControlSpec.action("nudgeLeft", "Nudge ◀").inGroup("Controller"),
              ControlSpec.action("select", "Push").inGroup("Controller"),
              ControlSpec.action("nudgeRight", "Nudge ▶").inGroup("Controller"),
              ControlSpec.action("nudgeDown", "Nudge ▼").inGroup("Controller"),
              ControlSpec.action("rotateLeft", "Turn left").inGroup("Controller"),
              ControlSpec.action("rotateRight", "Turn right").inGroup("Controller"),
              ControlSpec.action("back", "Back").inGroup("Controller"),
              ControlSpec.status("lastKey", "Last key")));

  private CarControlsSpec() {}
}
