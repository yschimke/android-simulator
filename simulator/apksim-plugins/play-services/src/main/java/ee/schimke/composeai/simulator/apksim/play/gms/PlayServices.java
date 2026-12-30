package ee.schimke.composeai.simulator.apksim.play.gms;

import android.content.ComponentName;
import android.content.Intent;
import dev.apksim.plugin.BoundServiceHandler;
import dev.apksim.plugin.CommandHandler;
import dev.apksim.plugin.PluginContext;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What apksim gives the plugin, for those of its classes that are not handed it, and the plugin's control commands, which
 * are all {@code plugin play-services NAME [ARGS...]}: apksim's own form, one command for a plugin.
 */
public final class PlayServices {
  private static final String ID = "play-services";
  private static final String STATE = "state";
  /** What {@code state} has beside each command's own answer: a command that answers in two words. */
  private static final List<String> MORE = List.of("google restore-key");

  /** What it leaves out: asking makes the app an app set id. */
  private static final Set<String> LEFT_OUT = Set.of("adid");

  private static volatile PluginContext context;
  private static final Map<String, CommandHandler> commands = Collections.synchronizedMap(new LinkedHashMap<>());
  private static final Set<String> used = ConcurrentHashMap.newKeySet();

  private PlayServices() {}

  /** Called for each Application, which a test run has many of. */
  public static void install(PluginContext context) {
    PlayServices.context = context;
    commands.clear();
    used.clear();
    context.addCommand("plugin " + ID, new CommandHandler() {
      @Override
      public String run(String[] args) throws Exception {
        String[] words = words(args);
        if (words.length == 1 && words[0].equals(STATE)) return state();
        CommandHandler handler = words.length == 0 ? null : commands.get(words[0]);
        return handler == null ? "usage: plugin " + ID + " state|" + String.join("|", commands.keySet()) + " [ARGS...]" : handler.run(words);
      }

      @Override
      public boolean changesApp(String[] args) {
        String[] words = words(args);
        CommandHandler handler = words.length == 0 ? null : commands.get(words[0]);
        return handler != null && handler.changesApp(words);
      }
    });
  }

  /** Without {@code plugin play-services}. */
  private static String[] words(String[] args) {
    return Arrays.copyOfRange(args, 2, args.length);
  }

  public static PluginContext context() {
    return context;
  }

  /**
   * Adds a part's command. Its bare name is kept beside {@code plugin play-services NAME}: this apksim does not have that form in
   * {@code adb shell} and in a test for a plugin that is not {@code api=1}.
   */
  public static void command(String name, CommandHandler handler) {
    commands.put(name, handler);
    context.addCommand(name, handler);
  }

  /** Adds the bound service of {@code part}, the name of its command, which the app {@link #used uses} once it binds to it. */
  public static void serve(String part, ComponentName service, Predicate<Intent> match, BoundServiceHandler handler) {
    context.addBoundService(service, match, intent -> {
      used(part);
      return handler.onBind(intent);
    });
  }

  /** The app uses {@code part}: its controls are worth showing. */
  public static void used(String part) {
    used.add(part);
  }

  /**
   * All parts in one line of JSON, so that a program can follow them with one command: {@code used}, the parts that the app has
   * asked something of, and {@code answers}, what each command answers without arguments. One that has an error to say is left out.
   */
  private static String state() throws JSONException {
    JSONObject answers = new JSONObject();
    for (String name : List.copyOf(commands.keySet())) if (!LEFT_OUT.contains(name)) answer(answers, name);
    for (String line : MORE) answer(answers, line);
    return new JSONObject().put("used", new JSONArray(used.stream().sorted().toList())).put("answers", answers).toString();
  }

  private static void answer(JSONObject answers, String line) throws JSONException {
    String[] words = line.split(" ");
    String said;
    try {
      said = commands.get(words[0]).run(words);
    } catch (Exception e) {  // one part's fault is not the others'
      return;
    }
    if (said != null && !said.startsWith("error: ") && !said.startsWith("usage: ")) answers.put(line, said);
  }
}
