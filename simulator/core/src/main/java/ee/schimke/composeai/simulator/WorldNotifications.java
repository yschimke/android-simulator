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
 * {@link PendingIntentTokens} references the world can send, and the notification's views as
 * this app's system UI draws them ({@link NotificationStream#drawViews}), for a shade in another
 * app's process to replay.
 *
 * <p>The other way, it keeps the stream's list of the other apps' notifications ({@link
 * NotificationStream#foreign}): it lists them when the world says the device's list changed, and
 * sends a person's tap, action, reply or dismissal of one through the world to its owner. As the
 * owner, it answers those for its own.
 *
 * <p>Requests go out in order, each once the last is answered: the world runs requests on threads
 * of its own, so a removal sent before its post was answered could overtake it.
 */
final class WorldNotifications {

  static final String POST = "notificationPost";
  static final String REMOVE = "notificationRemove";
  static final String LIST = "notificationList";
  static final String INTERACT = "notificationInteract";
  static final String CHANGED = "notificationsChanged";

  /** World → owner: a person acted on one of this app's notifications in another app's shade. */
  static final String TAP = "notificationTap";

  static final String ACTION = "notificationAction";
  static final String REPLY = "notificationReply";
  static final String DISMISS = "notificationDismiss";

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
    DeviceBus.on(TAP, (from, body, reply) -> reply.send(owner(from, TAP, body)));
    DeviceBus.on(ACTION, (from, body, reply) -> reply.send(owner(from, ACTION, body)));
    DeviceBus.on(REPLY, (from, body, reply) -> reply.send(owner(from, REPLY, body)));
    DeviceBus.on(DISMISS, (from, body, reply) -> reply.send(owner(from, DISMISS, body)));
    DeviceBus.onBroadcast(
        CHANGED,
        (from, body) -> {
          if (WorldServices.SYSTEM.equals(from)) list();
        });
  }

  /**
   * Lists the other apps' notifications for the stream, once now and again each time the world
   * says the list changed. The answer lands on the main thread, in the order asked.
   */
  void list() {
    JSONObject body = new Protocol.Json().put("full", true).put("others", true).object();
    synchronized (this) {
      listing =
          listing
              .handle((answer, failure) -> null)
              .thenCompose(
                  ignored ->
                      DeviceBus.request(WorldServices.SYSTEM, LIST, body, /* early= */ true))
              .thenAccept(
                  answer -> {
                    JSONArray posts = answer == null ? null : answer.optJSONArray("notifications");
                    if (posts == null) return;
                    new android.os.Handler(android.os.Looper.getMainLooper())
                        .post(() -> stream.foreign(posts));
                  });
    }
  }

  private CompletableFuture<?> listing = CompletableFuture.completedFuture(null);

  /**
   * A person's [interaction] ({@code tap}, {@code action}, {@code reply}, {@code dismiss}) of
   * another app's notification [item], sent through the world to its owner: the future has the
   * owner's answer.
   */
  CompletableFuture<JSONObject> interact(
      NotificationStream.Item item, String interaction, JSONObject extra) {
    JSONObject body;
    try {
      body = extra == null ? new JSONObject() : new JSONObject(extra.toString());
      body.put("package", item.foreign.pkg);
      body.put("key", item.foreign.key);
      body.put("interaction", interaction);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return DeviceBus.request(WorldServices.SYSTEM, INTERACT, body, /* early= */ false);
  }

  /**
   * Answers the world's [op] for one of this app's notifications, as the {@code notification}
   * command would act on it: a tap or action's {@code sent} with what it {@code started}, a
   * dismissal's {@code dismissed}.
   */
  private JSONObject owner(String from, String op, JSONObject body) throws JSONException {
    if (!WorldServices.SYSTEM.equals(from)) {
      return DeviceBus.error(from + " cannot act on " + app.getPackageName() + "'s notifications");
    }
    NotificationStream.Item item = stream.item(body.getString("key"));
    if (item.foreign != null) return DeviceBus.error("no notification " + body.getString("key"));
    switch (op) {
      case TAP:
        return sent(stream.tap(item));
      case ACTION:
        return sent(stream.action(item, body.getInt("action"), null));
      case REPLY:
        {
          String text = body.has("text") ? body.getString("text") : body.getString("choice");
          return sent(stream.action(item, body.getInt("action"), text));
        }
      default:
        {
          JSONObject result = stream.dismiss(item, body.optBoolean("clearAll"));
          if (!result.optBoolean("dismissed")) {
            return DeviceBus.error(item.key + " is " + result.optString("reason", "ongoing"));
          }
          return new Protocol.Json().put("dismissed", true).object();
        }
    }
  }

  /** A tap or action's result as the owner answers it: whether it was sent, and what it started. */
  private static JSONObject sent(JSONObject result) {
    JSONObject sent = result.optJSONObject("sent");
    Protocol.Json answer = new Protocol.Json().put("sent", sent != null);
    if (sent != null && sent.has("kind")) answer.put("started", sent.optString("kind"));
    return answer.object();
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
    JSONObject small = icon(n.getSmallIcon());
    if (small != null) body.put("smallIcon", small);
    NotificationStream.ViewRenderer renderer = stream.renderer();
    if (renderer != null) {
      try {
        JSONObject views = renderer.views(item);
        if (views != null) body.put("views", views);
      } catch (RuntimeException e) {
        System.err.println("world: notification " + item.key + " not drawn: " + e);
      }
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

  /** [icon] as an image of the post: drawn at the status bar's icon size. */
  private JSONObject icon(android.graphics.drawable.Icon icon) {
    if (icon == null) return null;
    android.graphics.drawable.Drawable drawable;
    try {
      drawable = icon.loadDrawable(app);
    } catch (RuntimeException e) {
      return null;
    }
    if (drawable == null) return null;
    int size = Math.round(24 * app.getResources().getDisplayMetrics().density);
    android.graphics.Bitmap bitmap =
        android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
    android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
    drawable.setBounds(0, 0, size, size);
    drawable.draw(canvas);
    return new Protocol.Json()
        .put("width", size)
        .put("height", size)
        .put("png", DisplayLists.png(bitmap))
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
