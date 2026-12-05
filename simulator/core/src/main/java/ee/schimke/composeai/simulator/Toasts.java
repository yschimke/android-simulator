package ee.schimke.composeai.simulator;

import java.util.ArrayDeque;
import java.util.Deque;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The toasts the app shows: each one an event ({@code toast}, with its text and duration) and kept
 * for the {@code toasts} command, newest last. A toast is the app's answer more often than not
 * ("No barcode found", "Not sent"), and Robolectric shows it nowhere a screenshot or the hierarchy
 * sees.
 */
public final class Toasts {

  private Toasts() {}

  private static final int KEPT = 50;

  private static final Deque<JSONObject> shown = new ArrayDeque<>();

  private static Protocol protocol;

  /** The control channel the {@code toast} events go to. */
  static void install(Protocol channel) {
    protocol = channel;
  }

  /** The app showed a toast of [text] ({@code null} for a custom view) for [duration]. */
  public static void shown(CharSequence text, int duration) {
    JSONObject toast = new JSONObject();
    try {
      toast.put("text", text == null ? JSONObject.NULL : text.toString());
      toast.put("duration", duration == 1 ? "long" : "short");
      toast.put("time", SimulatorClock.nowMillis());
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
    synchronized (shown) {
      shown.addLast(toast);
      while (shown.size() > KEPT) shown.removeFirst();
    }
    Protocol channel = protocol;
    if (channel != null) channel.event("toast", toast);
  }

  /** The {@code toasts} command: the recent toasts, oldest first; {@code clear} empties them. */
  static JSONObject command(JSONObject c) throws Exception {
    JSONArray list = new JSONArray();
    synchronized (shown) {
      for (JSONObject toast : shown) list.put(toast);
      if (c.optBoolean("clear")) shown.clear();
    }
    return new JSONObject().put("toasts", list);
  }
}
