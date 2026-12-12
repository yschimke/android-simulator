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
 * what a system UI in another process needs as well: the channel's importance, the intents as
 * records the world holds ({@link PendingIntentRecords}), recorded before the post, so the
 * notification and its intents outlive this process, and the notification's views as
 * this app's system UI draws them ({@link NotificationStream#drawViews}), for a shade in another
 * app's process to replay.
 *
 * <p>The other way, it keeps the stream's list of the other apps' notifications ({@link
 * NotificationStream#foreign}): it lists them when the world says the device's list changed, and
 * sends a person's tap, action, reply or dismissal of one through the world to the app that
 * posted it ({@code notificationAct}). It answers those for this app's own.
 *
 * <p>Requests go out in order, each once the last is answered: the world runs requests on threads
 * of its own, so a removal sent before its post was answered could overtake it.
 */
final class WorldNotifications {

  static final String POST = "notificationPost";
  static final String REMOVE = "notificationRemove";
  static final String LIST = "notificationList";
  /**
   * A person's tap, action, reply or dismissal of a notification: this app's shade sends it to the
   * world for another app's, and the world sends it on to this app for one of its own.
   */
  static final String ACT = "notificationAct";

  static final String CHANGED = "notificationsChanged";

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
    DeviceBus.on(ACT, (from, body, reply) -> reply.send(owner(from, body)));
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
    JSONObject body = new JSONObject();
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
   * A person's [act] ({@code tap}, {@code action}, {@code reply}, {@code dismiss}) of another app's
   * notification [item], with the act's fields [extra], sent through the world to the app that
   * posted it: the future has that app's answer.
   */
  CompletableFuture<JSONObject> act(NotificationStream.Item item, String act, JSONObject extra) {
    JSONObject body;
    try {
      body = extra == null ? new JSONObject() : new JSONObject(extra.toString());
      body.put("package", item.foreign.pkg);
      body.put("key", item.foreign.key);
      if (item.foreign.node != null) body.put("node", item.foreign.node);
      body.put("act", act);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return DeviceBus.request(WorldServices.SYSTEM, ACT, body, /* early= */ false);
  }

  /**
   * Does what a person did in another app's shade to one of this app's notifications, as the
   * {@code notification} command does: a tap, action or reply answers with what sending its
   * intent {@code started}; a dismissal with nothing. One that cannot be done throws the {@link
   * BusError} the reply carries: a dismissal of one that stays, for one.
   */
  private JSONObject owner(String from, JSONObject body) throws JSONException {
    if (!WorldServices.SYSTEM.equals(from)) {
      throw BusError.denied(
          from + " cannot act on " + app.getPackageName() + "'s notifications");
    }
    if (!app.getPackageName().equals(body.getString("package"))) {
      throw BusError.illegalState("no notification of " + body.getString("package") + " here");
    }
    NotificationStream.Item item = stream.own(body.getString("key"));
    switch (body.getString("act")) {
      case "tap":
        return started(stream.tap(item));
      case "action":
        return started(
            stream.action(item, body.getInt("action"), null, body.optBoolean("wearable")));
      case "reply":
        {
          String text = body.has("text") ? body.getString("text") : body.getString("choice");
          return started(
              stream.action(item, body.getInt("action"), text, body.optBoolean("wearable")));
        }
      case "click":
        {
          NotificationStream.ViewRenderer renderer = stream.renderer();
          if (renderer == null) throw BusError.illegalState(item.key + " has no controls drawn");
          return started(renderer.click(item, body.getString("view"), body.getInt("click")));
        }
      case "dismiss":
        {
          JSONObject result = stream.dismiss(item, body.optBoolean("clearAll"));
          if (!result.optBoolean("dismissed")) {
            throw BusError.illegalState(item.key + " is " + result.optString("reason", "ongoing"));
          }
          return new JSONObject();
        }
      default:
        throw BusError.badRequest("no act " + body.getString("act"));
    }
  }

  /** What sending a notification's intent started ({@link PendingIntents#send}'s kind). */
  private static JSONObject started(JSONObject result) {
    JSONObject sent = result.optJSONObject("sent");
    Protocol.Json answer = new Protocol.Json();
    if (sent != null && sent.has("kind")) answer.put("started", sent.optString("kind"));
    return answer.object();
  }

  /**
   * What this app's cards are drawn at: its display's width, density and night mode. A change
   * draws them again, and posts them again, so another app's shade shows them as they look now.
   */
  String drawnAt() {
    android.content.res.Configuration config = app.getResources().getConfiguration();
    android.util.DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    return metrics.widthPixels
        + "x"
        + metrics.density
        + (((config.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES)
            ? "n"
            : "");
  }

  /** Whether this device has a world to tell: {@code --world}. */
  static boolean enabled() {
    return WorldServices.enabled();
  }

  void posted(NotificationStream.Item item) {
    JSONObject body;
    List<Recorded> intents = new java.util.ArrayList<>();
    try {
      body = post(item, intents);
    } catch (JSONException | RuntimeException e) {
      System.err.println("world: notification " + item.key + " not posted: " + e);
      return;
    }
    send(POST, body, intents);
  }

  /**
   * One of a post's {@code PendingIntent}s, described where the app holds it: recorded with the
   * world before the post goes, and the post's [field] of [holder] then names the record.
   */
  private static final class Recorded {
    final JSONObject holder;
    final String field;
    final PendingIntent pending;
    final JSONObject description;

    final boolean mutable;

    Recorded(JSONObject holder, String field, PendingIntent pending) {
      this.holder = holder;
      this.field = field;
      this.pending = pending;
      this.description = PendingIntentRecords.describe(pending);
      this.mutable =
          !((org.robolectric.shadows.ShadowPendingIntent)
                  org.robolectric.shadow.api.Shadow.extract(pending))
              .isImmutable();
    }
  }

  /**
   * Records each of [intents] with the world, in order, and names its record in the post: {@code
   * {id, mutable}}. One the world refuses is left null, as no intent.
   */
  private static CompletableFuture<?> record(List<Recorded> intents) {
    CompletableFuture<?> done = CompletableFuture.completedFuture(null);
    for (Recorded intent : intents) {
      done =
          done.thenCompose(
              ignored ->
                  PendingIntentRecords.record(intent.pending, intent.description)
                      .handle(
                          (id, failure) -> {
                            if (failure != null) {
                              System.err.println("world: PendingIntent not recorded: " + failure);
                              return null;
                            }
                            try {
                              intent.holder.put(
                                  intent.field,
                                  new Protocol.Json()
                                      .put("id", id)
                                      .put("mutable", intent.mutable)
                                      .object());
                            } catch (JSONException e) {
                              throw new IllegalStateException(e);
                            }
                            return null;
                          }));
    }
    return done;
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

  private void send(String op, JSONObject body) {
    send(op, body, List.of());
  }

  private synchronized void send(String op, JSONObject body, List<Recorded> intents) {
    last =
        last.handle((answer, failure) -> null)
            .thenCompose(ignored -> record(intents))
            .thenCompose(
                ignored -> DeviceBus.request(WorldServices.SYSTEM, op, body, /* early= */ true))
            .whenComplete(
                (answer, failure) -> {
                  if (failure != null) {
                    System.err.println("world: " + op + ": " + BusError.of(failure));
                  }
                });
  }

  /**
   * [item] as a {@code notificationPost} body, its intents null until [intents], which this adds
   * them to, are recorded.
   */
  private JSONObject post(NotificationStream.Item item, List<Recorded> intents)
      throws JSONException {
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
    body.put("foregroundService", (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0);
    reference(body, "contentIntent", n.contentIntent, intents);
    reference(body, "deleteIntent", n.deleteIntent, intents);
    if (n.fullScreenIntent != null) {
      reference(body, "fullScreenIntent", n.fullScreenIntent, intents);
    }
    JSONArray actions = body.getJSONArray("actions");
    List<Notification.Action> declared = NotificationStream.actions(n);
    for (int i = 0; i < actions.length() && i < declared.size(); i++) {
      reference(actions.getJSONObject(i), "intent", declared.get(i).actionIntent, intents);
    }
    JSONArray wearable = body.optJSONArray("wearableActions");
    List<Notification.Action> wearableDeclared = NotificationStream.wearable(n);
    for (int i = 0; wearable != null && i < wearable.length() && i < wearableDeclared.size(); i++) {
      reference(wearable.getJSONObject(i), "intent", wearableDeclared.get(i).actionIntent, intents);
    }
    JSONObject small = icon(n.getSmallIcon(), 24);
    if (small != null) body.put("smallIcon", small);
    JSONObject large = icon(n.getLargeIcon(), 128);
    if (large != null) body.put("largeIcon", large);
    // Its card is drawn for another shade on the device, and only then: drawing it costs as much as
    // the post itself, on the main thread, and a lone app's shade is its own.
    NotificationStream.ViewRenderer renderer = othersShow() ? stream.renderer() : null;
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
      // A player's buttons are its actions' icons.
      for (int i = 0; i < actions.length() && i < declared.size(); i++) {
        JSONObject icon = icon(declared.get(i).getIcon(), 24);
        if (icon != null) actions.getJSONObject(i).put("icon", icon);
      }
    }
    return body;
  }

  /**
   * Whether another shade can show this app's notifications: another app on the device, or another
   * process of this app, each a simulator with a shade of its own. A paired watch's bridge does not
   * draw a phone's views.
   */
  private static boolean othersShow() {
    String peers = System.getProperty(DeviceBus.PEERS_PROPERTY);
    return (peers != null && !peers.isEmpty()) || AppProcesses.multi();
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

  /** [icon] as an image of the post, drawn [dp] square. */
  private JSONObject icon(android.graphics.drawable.Icon icon, int dp) {
    if (icon == null) return null;
    android.graphics.drawable.Drawable drawable;
    try {
      drawable = icon.loadDrawable(app);
    } catch (RuntimeException e) {
      return null;
    }
    if (drawable == null) return null;
    int size = Math.round(dp * app.getResources().getDisplayMetrics().density);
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

  /**
   * [holder]'s [field] names [pending]'s record once it is recorded: null until then, and for none.
   * Another app's {@code PendingIntent} (a stand-in this app holds) is not this app's to record.
   */
  private static void reference(
      JSONObject holder, String field, PendingIntent pending, List<Recorded> intents)
      throws JSONException {
    holder.put(field, JSONObject.NULL);
    if (pending != null && !PendingIntentTokens.owns(pending)) {
      intents.add(new Recorded(holder, field, pending));
    }
  }
}
