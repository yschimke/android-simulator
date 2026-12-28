package ee.schimke.composeai.simulator.apksim.appdata;

import android.app.Application;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;

/**
 * What the app keeps and what its content providers answer, for a control client: {@code plugin app-data} and
 * {@code db}, {@code prefs}, {@code datastore} or {@code content}. README.md.
 */
public final class AppDataPlugin implements ApksimPlugin {
  private static final String USAGE = "error: usage: plugin app-data db|prefs|datastore|content ... | later ID";

  private final Work work = new Work();

  @Override
  public String id() {
    return "app-data";
  }

  @Override
  public void onInstall(PluginContext context) {
    Application app = context.application();
    context.addCommand(args -> command(app, args));
  }

  private String command(Application app, String[] args) {
    switch (args.length == 0 ? "" : args[0]) {
      case "db":
        return work.start("db", () -> Databases.answer(app, args));
      case "prefs":
        return work.start("prefs", () -> Preferences.prefs(app, args));
      case "datastore":
        return work.start("datastore", () -> Preferences.datastore(app, args));
      case "content":
        return work.start("content", () -> Providers.answer(app.getContentResolver(), args).toString());
      case "later":
        return args.length == 2 ? work.later(args[1]) : USAGE;
      default:
        return USAGE;
    }
  }
}
