package ee.schimke.composeai.simulator;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPendingIntent;

/**
 * The notifications the app has posted, as a stream a watch's (or phone's) system UI shows, and the
 * things a person does to one: tap it, press an action, reply inline, dismiss it.
 *
 * <p>The model is the shadow notification manager's active notifications, compared each cycle with
 * the last, so posts, updates and cancels go out as {@code notification} events however the app
 * made them. A notification a device would not show — its channel blocked, or {@code
 * POST_NOTIFICATIONS} denied — is still listed, with {@code shown: false} and the reason, since an
 * agent testing that path wants to see it was dropped. {@code setTimeoutAfter} cancels as the
 * system does.
 *
 * <p>Works with or without the Wear system UI ({@link WearSystemUi}), which draws this stream as
 * cards. Runs on the main thread, inside the sandbox.
 */
final class NotificationStream {

  /**
   * One active notification: this app's, or another app's on the device ({@link #foreign}), whose
   * {@link #notification} is a stand-in built from its post, and whose key is {@code
   * <package>/<key>}.
   */
  static final class Item {
    final String key;
    final String tag;
    final int id;
    final Notification notification;
    final long postTime;
    /** Null for this app's own; else what the world said of another app's. */
    final Foreign foreign;

    Item(StatusBarNotification sbn) {
      this.tag = sbn.getTag();
      this.id = sbn.getId();
      this.key = keyOf(tag, id);
      this.notification = sbn.getNotification();
      this.postTime = sbn.getPostTime();
      this.foreign = null;
    }

    Item(Foreign foreign, Notification standIn) {
      this.tag = null;
      this.id = foreign.post.optInt("id");
      this.key = foreign.name();
      this.notification = standIn;
      this.postTime = foreign.post.optLong("postTime");
      this.foreign = foreign;
    }
  }

  /** Another app's notification, as its {@code notificationPost} told the world. */
  static final class Foreign {
    final String pkg;
    final String key;

    /** The paired device that bridged it here (a phone's, on its watch), or null for this one's. */
    final String node;

    final JSONObject post;

    Foreign(JSONObject post) {
      this.pkg = post.optString("package");
      this.key = post.optString("key");
      this.node = Protocol.string(post, "node");
      this.post = post;
    }

    /** {@code <package>/<key>}; a bridged one's, {@code <node>/<package>/<key>}. */
    String name() {
      return (node == null ? "" : node + "/") + pkg + "/" + key;
    }

    /** What names it to the world: its {@code package}, {@code key} and any {@code node}. */
    Protocol.Json named() {
      Protocol.Json json = new Protocol.Json().put("package", pkg).put("key", key);
      return node == null ? json : json.put("node", node);
    }

    boolean headsUp() {
      return post.optBoolean("headsUp");
    }

    /**
     * Whether this watch shows its {@code wearableActions} in place of its {@code actions}: a
     * phone's post, bridged here, whose {@code WearableExtender} has actions of its own.
     */
    boolean wearable() {
      JSONArray wearable = post.optJSONArray("wearableActions");
      return FormFactor.current() == FormFactor.WEAR && wearable != null && wearable.length() > 0;
    }

    /** One of its views ({@code collapsed}, {@code expanded}, {@code headsUp}), or null. */
    JSONObject view(String which) {
      JSONObject views = post.optJSONObject("views");
      return views == null ? null : views.optJSONObject(which);
    }
  }

  /**
   * Draws a notification's views as this app's system UI shows them, for a shade in another app's
   * process: a {@code views} object of {@code sim-sysui/1}, or null.
   */
  interface ViewRenderer {
    JSONObject views(Item item);

    /**
     * Clicks control [index] of a custom view's {@code notification_click} hits on [item]'s card
     * [view] ({@code collapsed}, {@code expanded}, {@code headsUp}), as another app's shade asked:
     * what sending its {@code PendingIntent} did, as {@code sent}.
     */
    default JSONObject click(Item item, String view, int index) {
      throw new IllegalStateException("this app's cards have no controls to click");
    }
  }

  private final Application app;
  private final Navigator navigator;
  private final Protocol protocol;
  final OngoingActivities ongoing;
  /** The active notifications as of the last cycle, by key, in posting order. */
  private Map<String, Item> active = new LinkedHashMap<>();
  /** Snoozed: cancelled now and posted again at the uptime given. */
  private final Map<String, Snoozed> snoozed = new LinkedHashMap<>();

  private final List<Runnable> listeners = new ArrayList<>();

  /** The device's world, told of each change; null without {@code --world}. */
  private final WorldNotifications world;

  /** The other apps' notifications the device shows, newest first, by key; empty off the world. */
  private Map<String, Item> foreign = new LinkedHashMap<>();

  private ViewRenderer renderer;

  /** Hear what the owner of another app's notification acted on here answered. */
  private final List<java.util.function.Consumer<JSONObject>> acted = new ArrayList<>();

  /** Keys this stream cancelled because their timeout passed, until a cycle sees them gone. */
  private final java.util.Set<String> timedOut = new java.util.HashSet<>();

  private static final class Snoozed {
    final Item item;
    final long until;

    Snoozed(Item item, long until) {
      this.item = item;
      this.until = until;
    }
  }

  NotificationStream(Application app, Navigator navigator, Protocol protocol) {
    this.app = app;
    this.navigator = navigator;
    this.protocol = protocol;
    this.ongoing = new OngoingActivities(app, this);
    this.world = WorldNotifications.enabled() ? new WorldNotifications(app, this) : null;
  }

  /** Called on the main thread after each change to the stream, for the system UI to redraw. */
  void onChange(Runnable listener) {
    listeners.add(listener);
  }

  /** Draws this app's notifications' views for the world from now on. */
  void drawViews(ViewRenderer renderer) {
    this.renderer = renderer;
  }

  ViewRenderer renderer() {
    return renderer;
  }

  /**
   * Hears, on the main thread, each act on another app's notification once its owner answered: the
   * {@code notificationAct} event, {@code package}, {@code key} and {@code act} with the owner's
   * answer ({@code started}) or the {@code error} it failed with.
   */
  void onActed(java.util.function.Consumer<JSONObject> listener) {
    acted.add(listener);
  }

  /** The {@code key} a command names a notification by: its id, or {@code tag:id}. */
  static String keyOf(String tag, int id) {
    return tag == null ? Integer.toString(id) : tag + ":" + id;
  }

  // ---------------------------------------------------------------------------------------------
  // Model

  /** One cycle: reports what was posted, updated or removed, and applies timeouts and snoozes. */
  void cycle() {
    if (world != null && !listed) {
      listed = true;
      world.list();
    }
    long now = SystemClock.uptimeMillis();
    for (Map.Entry<String, Snoozed> e : new ArrayList<>(snoozed.entrySet())) {
      if (e.getValue().until > now) continue;
      snoozed.remove(e.getKey());
      Item item = e.getValue().item;
      manager().notify(item.tag, item.id, item.notification);
    }
    Map<String, Item> next = new LinkedHashMap<>();
    for (StatusBarNotification sbn : activeNotifications()) {
      Item item = new Item(sbn);
      next.put(item.key, item);
    }
    boolean changed = false;
    for (Item item : next.values()) {
      Item before = active.get(item.key);
      if (before == null) {
        protocol.event("notification", describe(item, "posted"));
        if (world != null) world.posted(item);
        changed = true;
      } else if (before.notification != item.notification) {
        protocol.event("notification", describe(item, "updated"));
        if (world != null) world.posted(item);
        changed = true;
      }
    }
    for (Item item : active.values()) {
      if (!next.containsKey(item.key)) {
        protocol.event(
            "notification",
            new Protocol.Json().put("state", "removed").put("key", item.key).object());
        if (world != null) world.removed(item.key, removalReason(item.key));
        changed = true;
      }
    }
    active = next;
    long wall = System.currentTimeMillis();
    for (Item item : new ArrayList<>(active.values())) {
      long timeout = Build.VERSION.SDK_INT >= 26 ? item.notification.getTimeoutAfter() : 0;
      if (timeout > 0 && item.postTime + timeout <= wall) {
        timedOut.add(item.key);
        manager().cancel(item.tag, item.id);
      }
    }
    // Blocking the app's notifications or a channel (AppSettings) hides cards already shown: the
    // system UI redraws for that too, though no notification changed.
    String shown = visibility();
    if (!shown.equals(lastVisibility)) {
      changed |= lastVisibility != null;
      lastVisibility = shown;
    }
    if (world != null) {
      // Each notification's `shown` may have changed: the world hears them all again. The
      // permission counts here too (whyHidden reads it), though the system UI does not redraw for
      // it: a notification a grant reveals is not a new one to interrupt with.
      // So do the display's width, density and night mode, which the cards are drawn at.
      String forWorld = shown + "|" + postNotificationsGranted() + "|" + world.drawnAt();
      if (lastWorldVisibility != null && !forWorld.equals(lastWorldVisibility)) {
        for (Item item : active.values()) world.posted(item);
      }
      lastWorldVisibility = forWorld;
    }
    if (changed) for (Runnable listener : listeners) listener.run();
  }

  /** Whether the other apps' notifications were listed yet: once, on the first cycle. */
  private boolean listed;

  /**
   * The other apps' notifications, as the world listed them ({@code notificationList} with {@code
   * full}): those a device shows become items of the stream, each with a stand-in notification
   * built from its post. One whose post did not change keeps its item.
   */
  void foreign(JSONArray posts) {
    Map<String, Item> next = new LinkedHashMap<>();
    java.util.Set<String> nextReplaced = new java.util.HashSet<>();
    for (int i = 0; i < posts.length(); i++) {
      JSONObject post = posts.optJSONObject(i);
      if (post == null) continue;
      // A notification another device bridged here is never this process's, whatever its package.
      boolean own =
          !post.has("node") && app.getPackageName().equals(post.optString("package"));
      // What this process posted is in the stream already. Another process of this app (an
      // android:process service) is another JVM with its own notifications: those come from
      // the world, as another app's do, and its owner acts on them. One that posted a key this
      // process had posted too replaced it, as on a device, where the app has one list.
      if (own && active.containsKey(post.optString("key"))) {
        if (DeviceBus.address().equals(post.optString("process"))) continue;
        nextReplaced.add(post.optString("key"));
      }
      if (!post.optBoolean("shown") || post.optBoolean("groupSummary")) continue;
      Foreign f = new Foreign(post);
      String key = f.name();
      Item before = foreign.get(key);
      if (before != null && before.foreign.post.toString().equals(post.toString())) {
        next.put(key, before);
        continue;
      }
      try {
        next.put(key, new Item(f, ForeignNotifications.standIn(app, post)));
      } catch (RuntimeException e) {
        System.err.println("world: " + key + " not shown: " + e);
      }
    }
    boolean changed =
        !next.keySet().equals(foreign.keySet()) || !nextReplaced.equals(replaced);
    replaced = nextReplaced;
    if (!changed) {
      for (Map.Entry<String, Item> e : next.entrySet()) {
        changed |= foreign.get(e.getKey()) != e.getValue();
      }
    }
    foreign = next;
    if (changed) for (Runnable listener : listeners) listener.run();
  }

  /**
   * This process's keys that another process of the app posted since, as the world lists them: the
   * shade shows that one instead, as a device shows the app's latest post of a key.
   */
  private java.util.Set<String> replaced = java.util.Collections.emptySet();

  /** Why [key] went, as the world is told: a timeout or snooze this stream applied, else a cancel. */
  private String removalReason(String key) {
    if (timedOut.remove(key)) return WorldNotifications.TIMEOUT;
    if (snoozed.containsKey(key)) return WorldNotifications.SNOOZE;
    return WorldNotifications.CANCEL;
  }

  /** As {@link #lastVisibility}, with the {@code POST_NOTIFICATIONS} grant: what the world heard. */
  private String lastWorldVisibility;

  /**
   * The app's notifications setting, without its {@code POST_NOTIFICATIONS} grant (which {@code
   * areNotificationsEnabled} includes from Android 13): {@link #whyHidden} judges the grant itself,
   * with its exemptions.
   */
  private boolean notificationsSettingEnabled() {
    return AppSettings.notificationsSetting(app);
  }

  /** Whether the app holds {@code POST_NOTIFICATIONS}, on an API level that has it. */
  private boolean postNotificationsGranted() {
    return Build.VERSION.SDK_INT < 33
        || app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED;
  }

  /** What decides which notifications are shown, as of the last cycle ({@link #visibility}). */
  private String lastVisibility;

  /** Whether the app's notifications are on, and each channel's importance, as one string. */
  private String visibility() {
    NotificationManager manager = manager();
    StringBuilder out = new StringBuilder().append(manager.areNotificationsEnabled());
    if (Build.VERSION.SDK_INT >= 26) {
      for (NotificationChannel channel : manager.getNotificationChannels()) {
        out.append('|').append(channel.getId()).append('=').append(channel.getImportance());
      }
    }
    return out.toString();
  }

  private StatusBarNotification[] activeNotifications() {
    StatusBarNotification[] all = manager().getActiveNotifications();
    return all == null ? new StatusBarNotification[0] : all;
  }

  private NotificationManager manager() {
    return app.getSystemService(NotificationManager.class);
  }

  /** The active notifications, oldest first. */
  List<Item> items() {
    return new ArrayList<>(active.values());
  }

  /**
   * Those a device would show, newest first, as the stream orders them: the other apps' too, on a
   * device with a world.
   */
  List<Item> shown() {
    List<Item> shown = new ArrayList<>();
    for (Item item : active.values()) {
      if (whyHidden(item) == null && !replaced.contains(item.key)) shown.add(0, item);
    }
    if (!foreign.isEmpty()) {
      shown.addAll(foreign.values());
      shown.sort(java.util.Comparator.comparingLong((Item item) -> item.postTime).reversed());
    }
    return shown;
  }

  /** Whether [key] names a notification still active: this app's, or another's it shows. */
  boolean active(String key) {
    return active.containsKey(key) || foreign.containsKey(key);
  }

  /**
   * The notification a command names: {@code key}, this process's ({@link #own}) unless {@code
   * package} names another app on the device, or the key is one another process of this app
   * posted.
   */
  Item item(JSONObject c) throws JSONException {
    String key = keyArgument(c);
    String pkg = c.optString("package", app.getPackageName());
    String node = Protocol.string(c, "node");
    Item other = foreign.get((node == null ? "" : node + "/") + pkg + "/" + key);
    if (node != null && other == null) {
      throw new IllegalArgumentException("no notification " + key + " of " + pkg + " from " + node);
    }
    // A node names the device that bridged it, never this one.
    if (node != null) return other;
    // This process's own, else one another process of this app posted.
    if (pkg.equals(app.getPackageName()) && (other == null || active.containsKey(key))) {
      return own(key);
    }
    if (other == null) {
      throw new IllegalArgumentException("no notification " + key + " of " + pkg + " shown");
    }
    return other;
  }

  /** This app's active notification [key]: its id, or {@code tag:id}. */
  Item own(String key) {
    Item item = active.get(key);
    if (item == null) {
      // Not yet seen by a cycle: posted by the command before this one.
      for (StatusBarNotification sbn : activeNotifications()) {
        if (keyOf(sbn.getTag(), sbn.getId()).equals(key)) return new Item(sbn);
      }
      throw new IllegalArgumentException(
          "no active notification " + key + " (active: " + active.keySet() + ")");
    }
    return item;
  }

  /** Why a device would not show [item], or null when it would. */
  String whyHidden(Item item) {
    if (item.foreign != null) return null;
    if (Build.VERSION.SDK_INT >= 33
        && Permissions.targetSdk(app) >= 33
        && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        && !isMediaSession(item.notification)
        && !isCallNotification(item.notification)) {
      return "POST_NOTIFICATIONS denied";
    }
    if (!notificationsSettingEnabled()) return "notifications disabled for the app";
    NotificationChannel channel = channel(item.notification);
    if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
      return "channel " + channel.getId() + " is blocked";
    }
    return null;
  }

  /**
   * Whether [notification] is a media session's: a media style with its session token, which
   * Android 13 shows without {@code POST_NOTIFICATIONS} (a podcast app's player, AntennaPod's).
   */
  static boolean isMediaSession(Notification notification) {
    if (notification.extras == null
        || notification.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION) == null) {
      return false;
    }
    String template = notification.extras.getString(Notification.EXTRA_TEMPLATE);
    return template != null && template.endsWith("MediaStyle")
        || template != null && template.endsWith("MediaCustomViewStyle");
  }

  /**
   * Whether [notification] is an active call notification ({@code CallStyle} or {@code
   * CATEGORY_CALL}), which Android 13+ exempts from {@code POST_NOTIFICATIONS} and Android 14+
   * keeps non-dismissible.
   */
  static boolean isCallNotification(Notification notification) {
    if (Notification.CATEGORY_CALL.equals(notification.category)) return true;
    if (notification.extras == null) return false;
    String template = notification.extras.getString(Notification.EXTRA_TEMPLATE);
    return template != null && template.endsWith("CallStyle");
  }

  NotificationChannel channel(Notification notification) {
    if (Build.VERSION.SDK_INT < 26 || notification.getChannelId() == null) return null;
    return manager().getNotificationChannel(notification.getChannelId());
  }

  /** Whether [item] interrupts: a heads-up on a device. */
  boolean headsUp(Item item) {
    if (item.foreign != null) return item.foreign.headsUp();
    NotificationChannel channel = channel(item.notification);
    if (channel != null) return channel.getImportance() >= NotificationManager.IMPORTANCE_HIGH;
    @SuppressWarnings("deprecation")
    int priority = item.notification.priority;
    return priority >= Notification.PRIORITY_HIGH;
  }

  /** The children of a group summary, oldest first. */
  List<Item> children(Item summary) {
    List<Item> children = new ArrayList<>();
    String group = summary.notification.getGroup();
    if (group == null || !isSummary(summary) || summary.foreign != null) return children;
    for (Item item : active.values()) {
      if (item != summary && group.equals(item.notification.getGroup())) children.add(item);
    }
    return children;
  }

  static boolean isSummary(Item item) {
    return (item.notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
  }

  /** Whether [item] is a group child that a summary for its group collapses. */
  boolean collapsedUnderSummary(Item item) {
    String group = item.notification.getGroup();
    if (group == null || isSummary(item) || item.foreign != null) return false;
    for (Item other : active.values()) {
      if (other != item && isSummary(other) && group.equals(other.notification.getGroup())) {
        return true;
      }
    }
    return false;
  }

  /**
   * The actions the device offers for [notification]: on a watch its {@code WearableExtender}
   * actions when it has any, which replace the phone's, else (and on every other form factor) its
   * own.
   */
  static List<Notification.Action> actions(Notification notification) {
    List<Notification.Action> actions = new ArrayList<>();
    if (FormFactor.current() == FormFactor.WEAR && wearableActions(notification)) {
      @SuppressWarnings("deprecation")
      List<Notification.Action> wearable =
          new Notification.WearableExtender(notification).getActions();
      actions.addAll(wearable);
    } else if (notification.actions != null) {
      for (Notification.Action action : notification.actions) actions.add(action);
    }
    return actions;
  }

  static boolean wearableActions(Notification notification) {
    return !wearable(notification).isEmpty();
  }

  /** [notification]'s {@code WearableExtender} actions, which a watch shows in place of its own. */
  static List<Notification.Action> wearable(Notification notification) {
    @SuppressWarnings("deprecation")
    List<Notification.Action> wearable = new Notification.WearableExtender(notification).getActions();
    return wearable == null ? new ArrayList<>() : wearable;
  }

  // ---------------------------------------------------------------------------------------------
  // Commands

  /** The control-channel commands this class owns, or null when [name] is not one of them. */
  JSONObject command(String name, JSONObject c) throws JSONException {
    switch (name) {
      case "notifications":
        return list();
      case "notification":
        return act(c);
      case "ongoing":
        return ongoing.command(c);
      default:
        return null;
    }
  }

  static boolean changesUi(String name) {
    return name.equals("notification") || name.equals("ongoing");
  }

  /**
   * Every notification on the device: this app's, described, and with a world the other apps'
   * this app's shade shows, as their posts without the drawn icon and views.
   */
  private JSONObject list() throws JSONException {
    JSONArray array = new JSONArray();
    for (Item item : items()) array.put(describe(item, null));
    for (Item item : foreign.values()) {
      JSONObject post = new JSONObject(item.foreign.post.toString());
      post.remove("views");
      post.remove("smallIcon");
      array.put(post);
    }
    return new Protocol.Json()
        .put("notifications", array)
        .put("ongoing", ongoing.list())
        .object();
  }

  private JSONObject act(JSONObject c) throws JSONException {
    String op = c.optString("op", "tap");
    Item item = item(c);
    switch (op) {
      case "tap":
        return tap(item);
      case "action":
        return action(item, c.getInt("index"), null);
      case "reply":
        return action(item, c.optInt("index", -1), c.getString("text"));
      case "dismiss":
        return dismiss(item);
      case "snooze":
        {
          if (item.foreign != null) {
            throw new IllegalArgumentException(
                "snooze " + item.foreign.key + " in " + item.foreign.pkg + "'s own process");
          }
          long ms = c.optLong("ms", 60_000);
          snoozed.put(item.key, new Snoozed(item, SystemClock.uptimeMillis() + ms));
          manager().cancel(item.tag, item.id);
          return new Protocol.Json().put("key", item.key).put("snoozedMs", ms).object();
        }
      default:
        throw new IllegalArgumentException(
            "notification op is tap, action, reply, dismiss or snooze, not " + op);
    }
  }

  private static String keyArgument(JSONObject c) throws JSONException {
    Object key = c.get("key");
    return key instanceof Number ? Integer.toString(((Number) key).intValue()) : key.toString();
  }

  /**
   * Clicks control [index] of [item]'s card [view], another app's, as replayed here: its owner
   * clicks the same control of its own card ({@link ViewRenderer#click}).
   */
  JSONObject click(Item item, String view, int index) {
    if (item.foreign == null) {
      throw new IllegalArgumentException(item.key + " is this app's: its controls are its own");
    }
    return act(item, "click", new Protocol.Json().put("view", view).put("click", index).object());
  }

  /** Taps [item]: sends its content intent, and cancels it when it auto-cancels. */
  JSONObject tap(Item item) {
    if (item.foreign != null) return act(item, "tap", null);
    PendingIntent content = item.notification.contentIntent;
    if (content == null) {
      throw new IllegalStateException("notification " + item.key + " has no content intent");
    }
    JSONObject sent = send(content, null);
    if ((item.notification.flags & Notification.FLAG_AUTO_CANCEL) != 0) {
      manager().cancel(item.tag, item.id);
    }
    return new Protocol.Json().put("key", item.key).put("sent", sent).object();
  }

  /**
   * Presses action [index] of [item] (as {@link #actions} lists them). With [reply] the action's
   * {@code RemoteInput}s are filled in, as the watch's reply screen does, and an index of -1 picks
   * the first action that takes input.
   */
  JSONObject action(Item item, int index, String reply) {
    return action(item, index, reply, false);
  }

  /**
   * As {@link #action(Item, int, String)}; with [wearable], [index] is into the notification's
   * {@code WearableExtender} actions, as a paired watch showed them.
   */
  JSONObject action(Item item, int index, String reply, boolean wearable) {
    List<Notification.Action> actions =
        wearable ? wearable(item.notification) : actions(item.notification);
    if (index < 0 && reply != null) {
      for (int i = 0; i < actions.size(); i++) {
        RemoteInput[] inputs = actions.get(i).getRemoteInputs();
        if (inputs != null && inputs.length > 0) {
          index = i;
          break;
        }
      }
      if (index < 0) {
        throw new IllegalArgumentException("notification " + item.key + " has no reply action");
      }
    }
    if (index < 0 || index >= actions.size()) {
      throw new IllegalArgumentException(
          "notification " + item.key + " has " + actions.size() + " actions, no " + index);
    }
    if (item.foreign != null) {
      Protocol.Json extra = new Protocol.Json().put("action", index);
      if (item.foreign.wearable()) extra.put("wearable", true);
      if (reply != null) extra.put("text", reply);
      return act(item, reply == null ? "action" : "reply", extra.object());
    }
    Notification.Action action = actions.get(index);
    if (action.actionIntent == null) {
      throw new IllegalStateException("action " + index + " has no intent");
    }
    Intent fillIn = null;
    if (reply != null) {
      RemoteInput[] inputs = action.getRemoteInputs();
      if (inputs == null || inputs.length == 0) {
        throw new IllegalArgumentException("action " + index + " takes no reply");
      }
      fillIn = new Intent();
      Bundle results = new Bundle();
      for (RemoteInput input : inputs) results.putCharSequence(input.getResultKey(), reply);
      RemoteInput.addResultsToIntent(inputs, fillIn, results);
    }
    JSONObject sent = send(action.actionIntent, fillIn);
    return new Protocol.Json()
        .put("key", item.key)
        .put("action", action.title == null ? null : action.title.toString())
        .put("reply", reply)
        .put("sent", sent)
        .object();
  }

  /**
   * Whether a notification with [flags] may be dismissed by the user on API [sdk]. On Android 13
   * (API 33) foreground-service notifications became user-dismissible while unlocked; on Android 14
   * (API 34+) ongoing notifications in general became user-dismissible while unlocked, except from
   * "Clear all", on the lock screen, or for CallStyle / media session notifications.
   */
  static boolean canDismiss(
      int flags,
      boolean isCall,
      boolean isMedia,
      int sdk,
      boolean fromClearAll,
      boolean deviceLocked) {
    boolean ongoing = (flags & Notification.FLAG_ONGOING_EVENT) != 0;
    boolean noClear = (flags & Notification.FLAG_NO_CLEAR) != 0;
    boolean fgs = (flags & Notification.FLAG_FOREGROUND_SERVICE) != 0;
    if (!ongoing && !noClear) return true;
    if (fromClearAll) return false;
    if (isCall || isMedia) return false;
    if (sdk >= 34) return !deviceLocked;
    if (sdk == 33) return fgs && !deviceLocked;
    return false;
  }

  boolean canDismiss(Item item) {
    return canDismiss(
        item.notification.flags,
        isCallNotification(item.notification),
        isMediaSession(item.notification),
        Build.VERSION.SDK_INT,
        false,
        isDeviceLocked());
  }

  private boolean isDeviceLocked() {
    android.app.KeyguardManager km = app.getSystemService(android.app.KeyguardManager.class);
    return km != null && km.isKeyguardLocked();
  }

  /**
   * Swipes [item] away: sends its delete intent and cancels it, unless the platform keeps it
   * non-dismissible.
   */
  JSONObject dismiss(Item item) {
    return dismiss(item, false);
  }

  JSONObject dismiss(Item item, boolean fromClearAll) {
    boolean locked = isDeviceLocked();
    if (item.foreign != null) {
      // The owner decides against its own notification: the stand-in lacks flags that matter (a
      // foreground service's). This shade keeps only what is its own to decide: a locked
      // device, and Clear all leaving ongoing notifications.
      boolean ongoing = item.foreign.post.optBoolean("ongoing");
      if (locked || (fromClearAll && ongoing)) {
        return new Protocol.Json()
            .put("key", item.key)
            .put("dismissed", false)
            .put("reason", locked ? "locked" : "ongoing")
            .object();
      }
      JSONObject extra = fromClearAll ? new Protocol.Json().put("clearAll", true).object() : null;
      return act(item, "dismiss", extra);
    }
    boolean allowed =
        canDismiss(
            item.notification.flags,
            isCallNotification(item.notification),
            isMediaSession(item.notification),
            Build.VERSION.SDK_INT,
            fromClearAll,
            locked);
    if (!allowed) {
      String reason = locked ? "locked" : "ongoing";
      return new Protocol.Json()
          .put("key", item.key)
          .put("dismissed", false)
          .put("reason", reason)
          .object();
    }
    JSONObject sent =
        item.notification.deleteIntent == null ? null : send(item.notification.deleteIntent, null);
    manager().cancel(item.tag, item.id);
    return new Protocol.Json().put("key", item.key).put("dismissed", true).put("sent", sent)
        .object();
  }

  /** Dismisses every notification a person could: the stream's "clear all". */
  JSONObject clearAll() {
    JSONArray cleared = new JSONArray();
    for (Item item : items()) {
      if (dismiss(item, true).optBoolean("dismissed")) cleared.put(item.key);
    }
    JSONArray sent = new JSONArray();
    for (Item item : new ArrayList<>(foreign.values())) {
      if (!dismiss(item, true).has("act")) continue;
      sent.put(item.foreign.named().object());
    }
    Protocol.Json json = new Protocol.Json().put("cleared", cleared);
    if (sent.length() > 0) json.put("sent", sent);
    return json.object();
  }

  /**
   * Sends a person's [act] on another app's [item], with the act's fields [extra], through the
   * world to its owner. What returns now names it; the owner's answer comes later, as a {@code
   * notificationAct} event and to {@link #onActed}. A dismissal is not undone here when the owner
   * refuses it: the world's list keeps the notification, and the shade shows it again.
   */
  private JSONObject act(Item item, String act, JSONObject extra) {
    if (world == null) throw new IllegalStateException(item.key + " is not this app's");
    // The event is built from this, not from what returns: a caller may change that.
    String named =
        item.foreign.named().put("act", act).object().toString();
    world
        .act(item, act, extra)
        .whenComplete(
            (answer, failure) -> {
              JSONObject event;
              try {
                event = new JSONObject(named);
                JSONObject result =
                    failure != null
                        ? new Protocol.Json().put("error", BusError.of(failure).toJson()).object()
                        : answer;
                for (java.util.Iterator<String> k = result.keys(); k.hasNext(); ) {
                  String name = k.next();
                  event.put(name, result.get(name));
                }
              } catch (JSONException e) {
                throw new IllegalStateException(e);
              }
              new android.os.Handler(android.os.Looper.getMainLooper())
                  .post(
                      () -> {
                        protocol.event(WorldNotifications.ACT, event);
                        for (java.util.function.Consumer<JSONObject> listener : acted) {
                          listener.accept(event);
                        }
                      });
            });
    try {
      return new JSONObject(named);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Sends [pending] as the system does for the app ({@link PendingIntents}), with [fillIn] merged
   * into its intent; an immutable one drops the fill-in, as on a device, and says so.
   */
  JSONObject send(PendingIntent pending, Intent fillIn) {
    JSONObject sent = PendingIntents.send(pending, fillIn, navigator);
    ShadowPendingIntent shadow = Shadow.extract(pending);
    if (fillIn != null && shadow.isImmutable()) {
      try {
        sent.put("fillInDropped", "the PendingIntent is immutable");
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
    return sent;
  }

  // ---------------------------------------------------------------------------------------------
  // Description

  JSONObject describe(Item item, String state) {
    Notification n = item.notification;
    Bundle extras = n.extras;
    Protocol.Json json = new Protocol.Json();
    if (state != null) json.put("state", state);
    json.put("package", app.getPackageName());
    json.put("key", item.key);
    json.put("id", item.id);
    json.put("tag", item.tag);
    json.put("channel", n.getChannelId());
    json.put("category", n.category);
    json.put("group", n.getGroup());
    json.put("groupSummary", isSummary(item));
    json.put("ongoing", (n.flags & Notification.FLAG_ONGOING_EVENT) != 0);
    json.put("title", text(extras, Notification.EXTRA_TITLE));
    json.put("text", text(extras, Notification.EXTRA_TEXT));
    json.put("bigText", text(extras, Notification.EXTRA_BIG_TEXT));
    json.put("subText", text(extras, Notification.EXTRA_SUB_TEXT));
    JSONArray messages = messages(n);
    if (messages.length() > 0) json.put("messages", messages);
    json.put("picture", extras != null && extras.get(Notification.EXTRA_PICTURE) != null);
    JSONArray actions = new JSONArray();
    for (Notification.Action action : actions(n)) actions.put(describe(action));
    json.put("actions", actions);
    // A watch shows these in place of the actions; on a watch, they are the actions already.
    if (FormFactor.current() != FormFactor.WEAR && wearableActions(n)) {
      JSONArray wearable = new JSONArray();
      for (Notification.Action action : wearable(n)) wearable.put(describe(action));
      json.put("wearableActions", wearable);
    }
    // Whether a paired watch shows it (its world bridges it), and the tag a watch app's
    // BridgingManager excludes it by.
    json.put("localOnly", (n.flags & Notification.FLAG_LOCAL_ONLY) != 0);
    json.put(
        "bridgeTag",
        Build.VERSION.SDK_INT >= 26 ? new Notification.WearableExtender(n).getBridgeTag() : null);
    json.put("contentIntent", n.contentIntent != null);
    json.put("deleteIntent", n.deleteIntent != null);
    json.put("headsUp", headsUp(item));
    if (Build.VERSION.SDK_INT >= 26 && n.getTimeoutAfter() > 0) {
      json.put("timeoutAfterMs", n.getTimeoutAfter());
    }
    String hidden = whyHidden(item);
    json.put("shown", hidden == null);
    if (hidden != null) json.put("hiddenBecause", hidden);
    JSONObject ongoingActivity = ongoing.describe(n);
    if (ongoingActivity != null) json.put("ongoingActivity", ongoingActivity);
    return json.object();
  }

  private static JSONObject describe(Notification.Action action) {
    JSONArray inputs = new JSONArray();
    RemoteInput[] remoteInputs = action.getRemoteInputs();
    if (remoteInputs != null) {
      for (RemoteInput input : remoteInputs) {
        JSONArray choices = new JSONArray();
        if (input.getChoices() != null) {
          for (CharSequence choice : input.getChoices()) choices.put(choice.toString());
        }
        inputs.put(
            new Protocol.Json()
                .put("key", input.getResultKey())
                .put("label", input.getLabel() == null ? null : input.getLabel().toString())
                .put("choices", choices)
                .put("freeForm", input.getAllowFreeFormInput())
                .object());
      }
    }
    return new Protocol.Json()
        .put("title", action.title == null ? null : action.title.toString())
        .put("remoteInputs", inputs)
        .object();
  }

  /** {@code MessagingStyle}'s messages, oldest first, as {@code {sender, text}}. */
  static JSONArray messages(Notification n) {
    JSONArray array = new JSONArray();
    if (n.extras == null) return array;
    Parcelable[] messages = n.extras.getParcelableArray(Notification.EXTRA_MESSAGES);
    if (messages == null) return array;
    for (Parcelable p : messages) {
      if (!(p instanceof Bundle)) continue;
      Bundle m = (Bundle) p;
      CharSequence sender = m.getCharSequence("sender");
      if (sender == null && Build.VERSION.SDK_INT >= 28) {
        android.app.Person person = m.getParcelable("sender_person");
        if (person != null) sender = person.getName();
      }
      CharSequence text = m.getCharSequence("text");
      array.put(
          new Protocol.Json()
              .put("sender", sender == null ? null : sender.toString())
              .put("text", text == null ? null : text.toString())
              .object());
    }
    return array;
  }

  static String text(Bundle extras, String key) {
    if (extras == null) return null;
    CharSequence value = extras.getCharSequence(key);
    return value == null ? null : value.toString();
  }
}
