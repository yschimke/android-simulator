package ee.schimke.composeai.simulator.apksim.inspect;

import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.CommandHandler;
import dev.apksim.plugin.PluginContext;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * What looks into a running app, with nothing in its APK: the `strictmode`, `leaks`, `reads` and `ui theme` commands;
 * and what a control client does to it that apksim has no command for: `app-control` and `leaving`.
 */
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
    context.addCommand("strictmode", onMain(context, StrictModeWatch::command));
    context.addCommand(
        "leaks",
        new CommandHandler() {
          @Override
          public String run(String[] args) throws Exception {
            return Leaks.command(args);
          }

          @Override
          public boolean background(String[] args) {
            return true;
          }
        });
    context.addCommand("reads", PersonalReads::command);
    context.addCommand("ui theme", args -> ThemeReader.command(args, context.application()));
    AppControl.install(context.application());
    context.addCommand(AppControl.COMMAND, changing(a -> AppControl.command(a, context.application()), AppControl::changesApp));
    context.addCommand(LeavingApp.COMMAND, changing(a -> LeavingApp.command(a, context.application()), LeavingApp::changesApp));
    context.addActivityResultHandler(
        (from, intent, answer) -> {
          LeavingApp.started(context.application(), intent);
          return false;
        });
  }

  /**
   * {@code command} between two others of the main thread's tasks. apksim runs a plugin's command there without the app's
   * StrictMode policy, and puts that back afterwards: one that is about the policy has to be on its own.
   */
  private static CommandHandler onMain(PluginContext context, CommandHandler command) {
    return new CommandHandler() {
      @Override
      public String run(String[] args) throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        context.postOnMain(
            () -> {
              try {
                answer.complete(command.run(args));
              } catch (Exception e) {
                answer.completeExceptionally(e);
              }
            });
        return answer.get();
      }

      @Override
      public boolean background(String[] args) {
        return true;
      }
    };
  }

  private static CommandHandler changing(CommandHandler command, Predicate<String[]> changesApp) {
    return new CommandHandler() {
      @Override
      public String run(String[] args) throws Exception {
        try {
          return command.run(args);
        } catch (IllegalArgumentException | IllegalStateException e) {
          return "error: " + e.getMessage();  // what was asked is at fault, not this
        }
      }

      @Override
      public boolean changesApp(String[] args) {
        return changesApp.test(args);
      }
    };
  }
}
