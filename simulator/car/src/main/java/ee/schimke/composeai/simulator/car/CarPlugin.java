package ee.schimke.composeai.simulator.car;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;

/**
 * A car's input: the Car control panel, whose Touchscreen toggle switches between the AAOS
 * emulator's touchscreen and a car driven by a rotary controller alone. On for the {@code car} form
 * factor.
 */
public final class CarPlugin implements SimulatorPlugin {

  static final String FORM_FACTOR = "composeai.simulator.formFactor";

  @Override
  public String id() {
    return "car";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return "car".equalsIgnoreCase(environment.property(FORM_FACTOR, ""));
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    context.addControlPanel(new CarControls());
  }
}
