package ee.schimke.composeai.simulator;

import java.util.List;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * An engine's section of the {@link LaunchState}: the entries it applies, through its own control
 * command, when it is created (before {@code Application.onCreate}), and again after a {@code
 * clear}, so a reset returns to the launch state rather than past it to the built-in defaults.
 *
 * <pre>
 * private final EngineBaseline baseline = EngineBaseline.take("pay");
 *
 * private GmsPay(...) { ...; baseline.apply(this::handle); }
 *
 * public JSONObject command(JSONObject c) throws JSONException {
 *   return baseline.afterClear(c, handle(c), this::handle);
 * }
 * </pre>
 */
public final class EngineBaseline {

  /** An engine's command handler: one entry in, the engine's reply out. */
  public interface Handler {
    JSONObject handle(JSONObject command) throws JSONException;
  }

  private final String section;
  private final List<JSONObject> entries;

  private EngineBaseline(String section, List<JSONObject> entries) {
    this.section = section;
    this.entries = entries;
  }

  /**
   * Takes {@code section} from the launch state. A {@code clear} in it is an error: it would undo
   * the entries before it at launch, and loop on every later {@code clear}.
   */
  public static EngineBaseline take(String section) {
    List<JSONObject> entries = LaunchState.take(section);
    for (JSONObject entry : entries) {
      if (isClear(entry)) {
        throw new IllegalArgumentException(
            "state section '" + section + "' cannot clear; leave the entry out instead");
      }
    }
    return new EngineBaseline(section, entries);
  }

  /** Whether {@code command} resets its engine: {@code action: clear} or {@code clear: true}. */
  public static boolean isClear(JSONObject command) {
    String action = command.optString("action", "").trim().toLowerCase(Locale.ROOT);
    return action.equals("clear") || command.optBoolean("clear", false);
  }

  public boolean isEmpty() {
    return entries.isEmpty();
  }

  /** Applies every entry through {@code handler}, returning the last reply (null for none). */
  public JSONObject apply(Handler handler) {
    JSONObject last = null;
    for (JSONObject entry : entries) {
      try {
        last = handler.handle(entry);
      } catch (JSONException | RuntimeException e) {
        throw new IllegalArgumentException(
            "state section '" + section + "': " + e.getMessage(), e);
      }
    }
    return last;
  }

  /**
   * After {@code command} was handled with {@code reply}: when it was a {@code clear}, applies the
   * launch state again and returns the engine's reply to its last entry; otherwise {@code reply}.
   */
  public JSONObject afterClear(JSONObject command, JSONObject reply, Handler handler) {
    if (entries.isEmpty() || !isClear(command)) return reply;
    JSONObject reapplied = apply(handler);
    return reapplied != null ? reapplied : reply;
  }
}
