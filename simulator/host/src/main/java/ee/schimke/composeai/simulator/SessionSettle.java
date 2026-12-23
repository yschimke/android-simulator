package ee.schimke.composeai.simulator;

import java.util.Iterator;
import java.util.Set;
import org.json.JSONObject;

/**
 * Default settle durations after control-channel commands, before replying to the client.
 *
 * <p>Wear's {@code SwipeDismissableNavHost} dismiss transition takes ~400–500 ms, so {@code back}
 * settles longer on Wear unless the caller passes an explicit {@code settleMs}.
 */
final class SessionSettle {

  static final long DEFAULT_MS = 250;
  static final long DEFAULT_WEAR_BACK_MS = 600;

  private SessionSettle() {}

  static long defaultMs(String name, boolean changesUi, boolean wear) {
    // One event of a gesture still going on: a settle holds the channel, so the next one, and every
    // frame between, would wait for it, and a drag would move four times a second.
    if ("touch".equals(name)) return 0;
    if ("back".equals(name) && wear) return DEFAULT_WEAR_BACK_MS;
    return changesUi ? DEFAULT_MS : 0;
  }

  /** Keys every command may carry that do not, alone, make it act rather than read. */
  private static final Set<String> ADDRESSING =
      Set.of("id", "cmd", "device", "display", "package", "settleMs");

  /** Commands that only read: they answer without a settle whatever they carry. */
  private static final Set<String> READS =
      Set.of(
          "info",
          "hierarchy",
          "composition",
          "theme",
          "data",
          "screenshot",
          "displayList",
          "plugins",
          "version",
          "ping",
          "find",
          "nodeAt",
          "activities",
          "components",
          "services",
          "systemImage",
          "getprop",
          "instrument",
          "deviceProcess",
          "localSocket",
          "accessibility");

  /**
   * Commands that read a state when sent bare and change it with arguments: a permission answer
   * resumes the activity that asked, an incoming call or text shows its screen.
   */
  private static final Set<String> READ_BARE =
      Set.of(
          "permissions",
          "appops",
          "appSettings",
          "roles",
          "sms",
          "telephony",
          "credentials",
          "companion",
          "camera",
          "microphone",
          "audio",
          "localization",
          "playServices",
          "dataLayer",
          "weather",
          "toasts",
          "findings",
          "logcat",
          "packages",
          "http",
          "navigation");

  /**
   * Whether [name], a command the session's own engines do not classify, changes the UI. Reads
   * answer at once; everything else settles, as every command did before reads were told apart, so
   * a command nobody listed errs toward a correct screenshot rather than a fast one.
   */
  static boolean changesUi(String name, JSONObject command) {
    if (READS.contains(name)) return false;
    if (READ_BARE.contains(name)) return acts(command);
    if (name.equals("prefs")) {
      // A preference edit reaches the app's listeners (a settings screen redraws).
      String op = command == null ? "list" : command.optString("op", "list").trim();
      return op.equals("set") || op.equals("remove") || op.equals("clear");
    }
    return true;
  }

  private static boolean acts(JSONObject command) {
    if (command == null) return false;
    Iterator<String> keys = command.keys();
    while (keys.hasNext()) {
      if (!ADDRESSING.contains(keys.next())) return true;
    }
    return false;
  }
}
