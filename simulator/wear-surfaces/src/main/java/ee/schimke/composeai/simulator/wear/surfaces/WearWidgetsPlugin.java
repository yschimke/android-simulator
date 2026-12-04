package ee.schimke.composeai.simulator.wear.surfaces;

import ee.schimke.composeai.simulator.WearSurfaces;
import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.List;

/**
 * The tiles and Wear Widgets carousel's control panel ({@code wear-widgets}) on a watch with its
 * system UI: a switch per tile and widget the app offers, to add it to the carousel or take it out.
 */
public final class WearWidgetsPlugin implements SimulatorPlugin {

  @Override
  public String id() {
    return WearWidgetsControlsSpec.ID;
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return WearWatchFacePlugin.isWatch(environment);
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    if (!WearSurfaces.available()) return;
    List<WearSurfaces.CarouselItem> items = WearSurfaces.carousel();
    if (items.isEmpty()) return;
    context.addControlPanel(new WearWidgetsControls(items));
  }
}
