package ee.schimke.composeai.simulator.apksim.inspect;

import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.CommandHandler;
import dev.apksim.plugin.PluginContext;

/** What looks into a running app, with nothing in its APK: the `strictmode`, `leaks`, `reads` and `ui theme` commands. */
public final class InspectPlugin implements ApksimPlugin {
  @Override
  public String id() {
    return "inspect";
  }

  @Override
  public void onCall(String className, String method, Object[] args) {
    PersonalReads.called(className, method, args);
  }

  @Override
  public void onInstall(PluginContext context) {
    AppStack.install(context.application());
    PersonalReads.install(Boolean.parseBoolean(context.options().get("reads")));
    Marks.put(context.application(), context.options());
    if (Boolean.parseBoolean(context.options().get("strict"))) StrictModeWatch.on();
    Leaks.install(context.application());
    context.addCommand("strictmode", StrictModeWatch::command);
    context.addCommand(
        "leaks",
        new CommandHandler() {
          @Override
          public String handle(String[] args) throws Exception {
            return Leaks.command(args);
          }

          @Override
          public boolean background(String[] args) {
            return true;
          }
        });
    context.addCommand("reads", PersonalReads::command);
    context.addCommand("ui theme", args -> ThemeReader.command(args, context.application()));
  }
}
