package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.PendingIntent;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * This app's notifications, told to the device's world ({@code NotificationService} in {@code
 * :simulator-world}), which keeps the one list of every app's on the device: the app → world ops
 * of {@code sim-sysui/1} ({@code docs/schema/sim-sysui.schema.json}, {@code
 * docs/design/SIMULATOR_SYSUI_WORLD.md}).
 *
 * <p>{@link NotificationStream}'s cycle tells it what was posted, updated or removed, as it emits
 * the {@code notification} events. A post is the event's description of the notification, with
 * what a system UI in another process needs as well: the channel's importance, and the intents as
 * {@link PendingIntentTokens} references the world can send. The notification's views are not
 * drawn for the world yet (the design's step 3), so a post leaves them out.
 *
 * <p>Requests go out in order, each once the last is answered: the world runs requests on threads
 * of its own, so a removal sent before its post was answered could overtake it.
 */
final class WorldNotifications {

  static final String POST = "notificationPost";
  static final String REMOVE = "notificationRemove";

  /** Why a notification went: the app cancelled it, its timeout passed, or it was snoozed. */
  static final String CANCEL = "cancel";

  static final String TIMEOUT = "timeout";
  static final String SNOOZE = "snooze";

  private final Application app;
  private final NotificationStream stream;
  private CompletableFuture<?> last = CompletableFuture.completedFuture(null);

  WorldNotifications(Application app, NotificationStream stream) {
    this.app = app;
    this.stream = stream;
  }

  /** Whether this device has a world to tell: {@code --world}. */
  static boolean enabled() {
    return WorldServices.enabled();
  }

  void posted(NotificationStream.Item item) {
    JSONObject body;
    try {
      body = post(item);
    } catch (JSONException | RuntimeException e) {
      System.err.println("world: notification " + item.key + " not posted: " + e);
      return;
    }
    send(POST, body);
  }

  void removed(String key, String reason) {
    send(
        REMOVE,
        new Protocol.Json()
            .put("package", app.getPackageName())
            .put("key", key)
            .put("reason", reason)
            .object());
  }

  private synchronized void send(String op, JSONObject body) {
    last =
        last.handle((answer, failure) -> null)
            .thenCompose(
                ignored -> DeviceBus.request(WorldServices.SYSTEM, op, body, /* early= */ true))
            .whenComplete(
                (answer, failure) -> {
                  String error =
                      failure != null ? failure.toString() : Protocol.string(answer, "busError");
                  if (error != null) System.err.println("world: " + op + ": " + error);
                });
  }

  /** [item] as a {@code notificationPost} body. */
  JSONObject post(NotificationStream.Item item) throws JSONException {
    Notification n = item.notification;
    JSONObject body = stream.describe(item, null);
    body.put("package", app.getPackageName());
    body.put("channel", channel(n));
    body.put("postTime", item.postTime);
    body.put("when", n.when);
    body.put("sortKey", n.getSortKey() == null ? JSONObject.NULL : n.getSortKey());
    body.put("onlyAlertOnce", (n.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
    body.put("autoCancel", (n.flags & Notification.FLAG_AUTO_CANCEL) != 0);
    body.put("visibility", visibility(n.visibility));
    body.put("contentIntent", reference(n.contentIntent));
    body.put("deleteIntent", reference(n.deleteIntent));
    if (n.fullScreenIntent != null) body.put("fullScreenIntent", reference(n.fullScreenIntent));
    JSONArray actions = body.getJSONArray("actions");
    List<Notification.Action> declared = NotificationStream.actions(n);
    for (int i = 0; i < actions.length() && i < declared.size(); i++) {
      actions.getJSONObject(i).put("intent", reference(declared.get(i).actionIntent));
    }
    if (NotificationStream.isMediaSession(n)) {
      JSONArray compact = new JSONArray();
      int[] shown = n.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS);
      if (shown != null) for (int index : shown) compact.put(index);
      body.put("media", new Protocol.Json().put("compactActions", compact).object());
    }
    return body;
  }

  private JSONObject channel(Notification n) {
    NotificationChannel channel = stream.channel(n);
    if (channel == null) return new Protocol.Json().put("id", n.getChannelId()).object();
    return new Protocol.Json()
        .put("id", channel.getId())
        .put("importance", channel.getImportance())
        .put("name", channel.getName() == null ? null : channel.getName().toString())
        .object();
  }

  private static String visibility(int visibility) {
    switch (visibility) {
      case Notification.VISIBILITY_PUBLIC:
        return "public";
      case Notification.VISIBILITY_SECRET:
        return "secret";
      default:
        return "private";
    }
  }

  private static Object reference(PendingIntent pending) {
    return pending == null ? JSONObject.NULL : PendingIntentTokens.reference(pending);
  }
}
