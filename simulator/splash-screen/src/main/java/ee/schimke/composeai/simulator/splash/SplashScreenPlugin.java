package ee.schimke.composeai.simulator.splash;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

/**
 * The Android 12+ system splash screen: a starting window over each launch from the launcher
 * (and a cold start's first activity) until the app draws its first frame. See {@link
 * StartingWindows}. {@code --disable-plugin splash-screen} launches without it.
 */
public final class SplashScreenPlugin implements SimulatorPlugin {
  /**
   * Made inside the sandbox. The plugin itself is also loaded outside it, where android classes are
   * stubs or absent, so this class names none: {@link StartingWindows} does.
   */
  private StartingWindows windows;

  @Override
  public String id() {
    return "splash-screen";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.apiLevel() >= 31;
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    // Before Application.onCreate, so the cold start's first activity gets its splash.
    windows = StartingWindows.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    if (windows != null) windows.setSession(context);
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("splash");
  }

  @Override
  public boolean changesUi(String commandName) {
    return true;
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    return windows != null ? windows.commandOnMain(payload) : new JSONObject();
  }

  @Override
  public void onCycle() {
    if (windows != null) windows.onCycle();
  }
}
