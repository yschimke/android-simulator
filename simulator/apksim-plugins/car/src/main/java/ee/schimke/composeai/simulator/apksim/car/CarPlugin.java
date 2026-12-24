package ee.schimke.composeai.simulator.apksim.car;

import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.CommandHandler;
import dev.apksim.plugin.PluginContext;
import java.util.Set;

/** The `car` control command: a car's host for the app's Car App Library service ({@link CarScreen}). */
public final class CarPlugin implements ApksimPlugin {
  private static final Set<String> QUERIES = Set.of("status", "info", "list");

  @Override
  public String id() {
    return "car";
  }

  @Override
  public void onInstall(PluginContext context) {
    context.addCommand(
        "car",
        new CommandHandler() {
          @Override
          public String handle(String[] args) {
            return CarScreen.command(context, args);
          }

          @Override
          public boolean changesApp(String[] args) {
            return args.length > 1 && !QUERIES.contains(args[1]);
          }
        });
  }
}
