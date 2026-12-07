package ee.schimke.composeai.simulator.car;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Car control panel's controls: whether the car's display is a touchscreen, or a car driven by
 * a rotary controller alone, where nothing is in touch mode and the first item shows focused. No
 * Android here: the panel previews describe it from this.
 */
public final class CarControlsSpec {

  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "car",
          "Car",
          11,
          Arrays.asList(
              ControlSpec.toggle("touchscreen", "Touchscreen"), ControlSpec.status("input", "Input")));

  private CarControlsSpec() {}
}
