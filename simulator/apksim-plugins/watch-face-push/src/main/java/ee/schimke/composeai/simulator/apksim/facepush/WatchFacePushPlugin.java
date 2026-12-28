package ee.schimke.composeai.simulator.apksim.facepush;

import com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.facepush.slots.PushedFaces;

/** Watch Face Push for apksim's watch. README.md. */
public final class WatchFacePushPlugin implements ApksimPlugin {
  @Override
  public String id() {
    return "watch-face-push";
  }

  @Override
  public void onInstall(PluginContext context) {
    // Not a field: the class is the app's too, and is not to be loaded with this one.
    PushedFaces faces = PushedFaces.ONLY;
    faces.reset();
    faces.install(context);
    context.addWearManager(
        WatchFacePushManager.class.getName(), app -> new WatchFacePushManager(app, faces));
    context.addCommand("facepush", args -> faces.describe());
  }
}
