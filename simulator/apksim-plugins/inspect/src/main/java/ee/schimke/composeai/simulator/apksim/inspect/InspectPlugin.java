package ee.schimke.composeai.simulator.apksim.inspect;

import android.app.Application;
import android.os.StrictMode;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;

/**
 * What looks into a running app, with nothing in its APK, and what a control client does to it that apksim has no
 * command for: {@code plugin inspect} and {@code strictmode}, {@code leaks}, {@code theme}, {@code app-control} or
 * {@code leaving}. README.md.
 */
public final class InspectPlugin implements ApksimPlugin {
  /** The system property that has StrictMode on from before the app's own code runs. */
  private static final String STRICT = "composeai.simulator.strictMode";

  private static final String USAGE = "error: usage: plugin inspect strictmode|leaks|theme|app-control|leaving ... | later ID";

  private final Later later = new Later();

  @Override
  public String id() {
    return "inspect";
  }

  @Override
  public void onInstall(PluginContext context) {
    Application app = context.application();
    AppStack.install(app);
    if (Boolean.getBoolean(STRICT)) StrictModeWatch.on();
    Leaks.install(app);
    AppControl.install(app);
    context.addCommand(args -> command(app, args));
    // Only looks: every start goes on as it would without this.
    context.addActivity(
        intent -> {
          LeavingApp.started(app, intent);
          return false;
        },
        (from, intent, result) -> {});
  }

  private String command(Application app, String[] args) throws Exception {
    String what = args.length == 0 ? "" : args[0];
    // About the app's policy, so under it.
    if (what.equals("strictmode")) return StrictModeWatch.command(args);
    // What this reads or writes to answer is not the app's doing: its policy must not judge it, or end it.
    StrictMode.ThreadPolicy policy = StrictMode.getThreadPolicy();
    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX);
    try {
      return switch (what) {
        case "leaks" -> later.start("leaks", () -> Leaks.command(args));
        case "later" -> args.length == 2 ? later.answer(args[1]) : USAGE;
        case "theme" -> ThemeReader.command(args, app);
        case AppControl.COMMAND -> AppControl.command(args, app);
        case LeavingApp.COMMAND -> LeavingApp.command(args, app);
        default -> USAGE;
      };
    } catch (IllegalArgumentException | IllegalStateException e) {
      return "error: " + e.getMessage(); // what was asked is at fault, not this
    } finally {
      StrictMode.setThreadPolicy(policy);
    }
  }
}
