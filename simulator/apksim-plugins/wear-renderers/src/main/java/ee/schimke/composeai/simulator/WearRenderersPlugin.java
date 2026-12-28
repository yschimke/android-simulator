package ee.schimke.composeai.simulator;

import android.app.Application;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;

/**
 * Draws the app's tiles and Wear Widgets on apksim as the simulator draws them: apksim's {@code
 * tile} command asks this before its own tile host. In the simulator's package for its classes.
 */
public final class WearRenderersPlugin implements ApksimPlugin {
  @Override
  public void onInstall(PluginContext context) {
    Application app = context.application();
    SystemData systemData = new SystemData(WearRenderersPlugin.class.getClassLoader());
    context.addTileRenderer(
        request ->
            request.widget()
                ? new WidgetPage(app, systemData, request)
                : new TilePage(app, systemData, request));
  }
}
