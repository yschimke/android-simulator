package ee.schimke.composeai.simulator;

import android.app.PendingIntent;
import android.content.Intent;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPendingIntent;

/**
 * Sends a {@code PendingIntent} on the app's behalf, as the system does when a person taps
 * something the app handed over (a widget's click, a pin request's callback). Robolectric's own
 * {@code send} only records an activity or service start, and delivers a broadcast to runtime
 * receivers alone; this goes through {@link Navigator}, so an activity lands on the back stack, a
 * broadcast reaches manifest receivers too (Glance's action receiver is one), and a service starts.
 */
final class PendingIntents {

  /**
   * Sends [pending], with [fillIn] filled into its intent unless the pending intent is immutable,
   * and reports what it became.
   */
  static JSONObject send(PendingIntent pending, Intent fillIn, Navigator navigator) {
    return send(pending, fillIn, navigator, false);
  }

  /**
   * As {@link #send(PendingIntent, Intent, Navigator)}; [accepted] is a send already accepted for
   * it, a one-shot PendingIntent's, which that send consumed ({@link PendingIntentTokens}).
   */
  static JSONObject send(
      PendingIntent pending, Intent fillIn, Navigator navigator, boolean accepted) {
    return send(pending, null, fillIn, navigator, accepted);
  }

  /**
   * As {@link #send(PendingIntent, Intent, Navigator)}, with [code] as a broadcast's result code,
   * as {@code PendingIntent.send(code)} gives it.
   */
  static JSONObject send(PendingIntent pending, int code, Intent fillIn, Navigator navigator) {
    return send(pending, code, fillIn, navigator, false);
  }

  private static JSONObject send(
      PendingIntent pending,
      Integer code,
      Intent fillIn,
      Navigator navigator,
      boolean accepted) {
    // Another app's or process's, which this one holds (a notification action, an alarm's
    // operation), or an activity's pending result: sent as its creator sends it.
    if (!accepted && PendingIntentTokens.owns(pending)) {
      try {
        PendingIntentTokens.send(pending, code == null ? 0 : code, fillIn);
      } catch (PendingIntent.CanceledException e) {
        throw new IllegalStateException("the PendingIntent was cancelled", e);
      }
      return new Protocol.Json().put("kind", "creator").object();
    }
    ShadowPendingIntent shadow = Shadow.extract(pending);
    if (shadow.isCanceled() && !accepted) {
      throw new IllegalStateException("the PendingIntent was cancelled");
    }
    Intent[] saved = shadow.getSavedIntents();
    if (saved == null || saved.length == 0) {
      throw new IllegalStateException("the PendingIntent carries no intent");
    }
    Intent[] intents = new Intent[saved.length];
    for (int i = 0; i < saved.length; i++) intents[i] = new Intent(saved[i]);
    Intent last = intents[intents.length - 1];
    if (fillIn != null && !shadow.isImmutable()) last.fillIn(fillIn, 0);
    Protocol.Json json = new Protocol.Json().put("intent", Intents.toJson(last));
    if (shadow.isActivity()) {
      JSONArray started = new JSONArray();
      for (Intent intent : intents) {
        started.put(navigator.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), -1));
      }
      return json.put("kind", "activity").put("result", started).object();
    }
    if (shadow.isBroadcast()) {
      return json.put("kind", "broadcast").put("result", navigator.broadcast(last, code)).object();
    }
    if (shadow.isService() || shadow.isForegroundService()) {
      // One of the app's services that another of its processes runs (android:process), or
      // another app's: started there, through the app's own process-aware startService.
      if (DeviceServices.ownerOf(last) != null) {
        android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
        android.content.ComponentName started =
            shadow.isForegroundService()
                ? app.startForegroundService(last)
                : app.startService(last);
        return json.put("kind", "service")
            .put("result", started == null ? null : started.flattenToString())
            .object();
      }
      return json.put("kind", "service").put("result", navigator.startService(last)).object();
    }
    throw new IllegalStateException("unknown PendingIntent kind for " + last);
  }

  private PendingIntents() {}
}
