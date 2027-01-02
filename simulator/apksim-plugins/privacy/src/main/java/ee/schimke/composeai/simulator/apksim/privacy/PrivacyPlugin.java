package ee.schimke.composeai.simulator.apksim.privacy;

import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.inspect.AppStack;

/**
 * What an app reads of its user: the `reads` command, and the values it is to find. Apart from the inspect plugin, as it
 * needs to hear of the framework's calls, which aglose's plugin API has nothing for: only our fork's loader runs it.
 */
public final class PrivacyPlugin implements ApksimPlugin {
  @Override
  public String id() {
    return "privacy";
  }

  @Override
  public void onCall(String className, String method, Object[] args) {
    PersonalReads.called(className, method, args);
  }

  @Override
  public void onInstall(PluginContext context) {
    AppStack.install(context.application());
    Marks.put(context.application(), context.options());
    context.addCommand("reads", PersonalReads::command);
  }
}
