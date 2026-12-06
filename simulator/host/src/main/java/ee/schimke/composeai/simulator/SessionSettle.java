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
    if ("back".equals(name) && wear) return DEFAULT_WEAR_BACK_MS;
    return changesUi ? DEFAULT_MS : 0;
  }

  /** Keys every command may carry that do not, alone, make it act rather than read. */
  private static final Set<String> ADDRESSING =
      Set.of("id", "cmd", "device", "display", "package", "settleMs");

  /**
   * Whether [name], one of the commands the session's own list leaves out, changes the UI: gestures
   * and input focus always; commands that read a state bare and change it with arguments (a
   * permission answer resumes the activity that asked, an incoming call or text shows its screen)
   * only when [command] carries more than its addressing, so a bare read answers at once.
   */
  static boolean changesUi(String name, JSONObject command) {
    switch (name) {
      case "touch":
      case "scroll":
      case "zoom":
      case "focus":
      case "screenReader":
        return true;
      case "permissions":
      case "appops":
      case "appSettings":
      case "roles":
      case "sms":
      case "telephony":
      case "credentials":
      case "companion":
      case "camera":
      case "microphone":
      case "audio":
      case "localization":
      case "playServices":
      case "dataLayer":
      case "weather":
        return acts(command);
      // A preference edit reaches the app's listeners (a settings screen redraws); list and get
      // only read.
      case "prefs":
        {
          String op = command == null ? "list" : command.optString("op", "list").trim();
          return op.equals("set") || op.equals("remove") || op.equals("clear");
        }
      default:
        return false;
    }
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
