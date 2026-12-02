package ee.schimke.composeai.simulator.wear.complications;

import android.content.Context;
import android.content.res.Configuration;
import com.google.wear.services.complications.ComplicationsManager;
import ee.schimke.composeai.simulator.WearManagers;
import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

/**
 * The Wear SDK's complications service ({@code com.google.wear.services.complications}) on a
 * simulated watch. A watch on API 34+ has the Wear SDK, and androidx.wear.watchface's update
 * requester asks it for {@code ComplicationsManager}; this plugin gives the watch one, backed by
 * the complication slots its watch face host has bound. Command {@code wearComplications} lists
 * the active slots and what apps pushed to them.
 */
public final class WearComplicationsPlugin implements SimulatorPlugin {

  @Override
  public String id() {
    return "wear-complications";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.apiLevel() >= 34;
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    WearComplications.reset();
    WearManagers.register(
        ComplicationsManager.class, c -> isWatch(c) ? new ComplicationsManager(c) : null);
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    context.addControlPanel(new WearComplicationsControls());
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("wearComplications");
  }

  @Override
  public boolean changesUi(String commandName) {
    return false;
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    return WearComplications.status();
  }

  @Override
  public void onShutdown() {
    WearManagers.unregister(ComplicationsManager.class);
  }

  private static boolean isWatch(Context context) {
    int type = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
    return type == Configuration.UI_MODE_TYPE_WATCH;
  }
}
