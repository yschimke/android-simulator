package ee.schimke.composeai.simulator;

import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowAppOpsManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowNotificationManager;
import org.robolectric.shadows.ShadowNotificationManager;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.shadows.ShadowSettings;

/**
 * The app's settings that the system keeps for it and a device's Settings changes: the ones an app
 * sends the user to Settings for ({@code Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS},
 * {@code ACTION_REQUEST_SCHEDULE_EXACT_ALARM}, {@code ACTION_MANAGE_OVERLAY_PERMISSION}, …), and
 * whether its notifications and each of its channels are on.
 *
 * <p>Each is held where the app's own calls read it, so {@code isIgnoringBatteryOptimizations},
 * {@code canScheduleExactAlarms}, {@code Settings.canDrawOverlays}, {@code Settings.System.canWrite},
 * {@code canRequestPackageInstalls}, {@code Environment.isExternalStorageManager}, {@code
 * canUseFullScreenIntent}, {@code areNotificationsEnabled} and a channel's {@code getImportance}
 * answer as on a device once it changes, with the broadcasts a device sends then. The app-op ones
 * are also its {@code AppOpsManager} mode, so {@code unsafeCheckOpNoThrow} agrees.
 *
 * <p>The {@code appSettings} command sets and reads them; adb's {@code appops set} and {@code
 * dumpsys deviceidle whitelist} reach the same ones. Each change is an {@code appSettings} event. A
 * {@code restart} keeps them ({@link #saveTo}, {@link #restore}), as a device keeps an app's
 * settings across a process restart.
 */
public final class AppSettings {

  /** A setting: its name in the command and its app op, if it has one. */
  public enum Setting {
    UNRESTRICTED_BATTERY("unrestrictedBattery", null, 0),
    EXACT_ALARMS("exactAlarms", "android:schedule_exact_alarm", 31),
    OVERLAY("overlay", AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, 23),
    WRITE_SETTINGS("writeSettings", AppOpsManager.OPSTR_WRITE_SETTINGS, 23),
    INSTALL_UNKNOWN_APPS("installUnknownApps", "android:request_install_packages", 26),
    ALL_FILES_ACCESS("allFilesAccess", "android:manage_external_storage", 30),
    FULL_SCREEN_INTENT("fullScreenIntent", "android:use_full_screen_intent", 34),
    NOTIFICATIONS("notifications", null, 0);

    final String id;
    final String op;

    /** The API level its app op appeared in: an older platform has no such op to set. */
    final int opSdk;

    Setting(String id, String op, int opSdk) {
      this.id = id;
      this.op = op;
      this.opSdk = opSdk;
    }

    /** Whether this platform has its app op. */
    boolean hasOp() {
      return op != null && Build.VERSION.SDK_INT >= opSdk;
    }

    /** The setting [id] names, or null. */
    static Setting byId(String id) {
      for (Setting setting : values()) if (setting.id.equals(id)) return setting;
      return null;
    }

    /** The setting whose app op is [op] (`android:system_alert_window`), or null. */
    static Setting byOp(String op) {
      for (Setting setting : values()) if (op.equals(setting.op)) return setting;
      return null;
    }
  }

  /** The snapshot a {@code restart} carries them in, beside the permissions'. */
  static final String SNAPSHOT_FILE = "app-settings.json";

  private static final String[] IMPORTANCE = {"none", "min", "low", "default", "high"};

  /**
   * Channel importances the user set and a restart kept ({@link #install}): applied again when the
   * app creates each channel ({@link #channelCreated}), as a device keeps a channel's settings
   * however often the app creates it.
   */
  private static final Map<String, Integer> keptChannels =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Whether full-screen intents are allowed: {@code canUseFullScreenIntent}'s answer. */
  private static volatile boolean fullScreenIntent = true;

  private final Application app;
  private final Protocol protocol;
  /** Sends a broadcast as the system does ({@code Navigator#broadcast}). */
  private final java.util.function.Consumer<Intent> broadcaster;

  public AppSettings(
      Application app, Protocol protocol, java.util.function.Consumer<Intent> broadcaster) {
    this.app = app;
    this.protocol = protocol;
    this.broadcaster = broadcaster;
    this.grants =
        (name, on) -> {
          org.robolectric.shadows.ShadowApplication shadowApp = Shadow.extract(app);
          if (on) shadowApp.grantPermissions(name);
          else shadowApp.denyPermissions(name);
        };
  }

  /** Grants or revokes a runtime permission a setting stands for: Robolectric's alone by default. */
  private java.util.function.BiConsumer<String, Boolean> grants;

  /**
   * Routes the runtime permissions a setting stands for (the notifications switch is {@code
   * POST_NOTIFICATIONS}) through [permissions], so its model keeps them.
   */
  public void grantsThrough(Permissions permissions) {
    this.grants = permissions::setGranted;
  }

  /**
   * The app created [channel] (or created it again, as it does on every start): the importance the
   * user set for it, if any, replaces the one the app asked for, as on a device.
   */
  public static void channelCreated(NotificationChannel channel) {
    Integer kept = channel == null ? null : keptChannels.get(channel.getId());
    if (kept != null) channel.setImportance(kept);
  }

  /** Forgets the kept channel importances: a test's fresh app. */
  static void forgetChannels() {
    keptChannels.clear();
  }

  /** What {@code NotificationManager.canUseFullScreenIntent} answers. */
  public static boolean canUseFullScreenIntent() {
    return fullScreenIntent;
  }

  /**
   * The {@code appSettings} command: with {@code set} ({@code {"overlay": true, …}}) and {@code
   * channels} ({@code {"<id>": "none" | "min" | "low" | "default" | "high"}}) changes those, then
   * answers every setting as the app reads it, with {@code changed}.
   */
  public JSONObject command(JSONObject c) throws JSONException {
    JSONObject changed = new JSONObject();
    JSONObject set = c.optJSONObject("set");
    if (set != null) {
      for (Iterator<String> it = set.keys(); it.hasNext(); ) {
        String id = it.next();
        Setting setting = Setting.byId(id);
        if (setting == null) {
          throw new IllegalArgumentException(
              "no app setting " + id + "; there are " + ids());
        }
        if (set(setting, set.getBoolean(id))) changed.put(id, set.getBoolean(id));
      }
    }
    JSONObject channels = c.optJSONObject("channels");
    if (channels != null) {
      for (Iterator<String> it = channels.keys(); it.hasNext(); ) {
        String id = it.next();
        if (setChannel(id, channels.getString(id))) changed.put("channel:" + id, channels.get(id));
      }
    }
    return describe().put("changed", changed);
  }

  /**
   * Sets [setting] to [on] as Settings would, sending what a device sends when it changes and
   * reporting it as an {@code appSettings} event; false when it already was.
   */
  public boolean set(Setting setting, boolean on) {
    if (read(setting) == on) return false;
    // From Android 13 the app's notifications switch is its POST_NOTIFICATIONS grant: turning it
    // off only denies the grant, so granting it again (a permissions command or the app's own
    // request) turns notifications back on, as on a device.
    boolean grant =
        setting == Setting.NOTIFICATIONS
            && Build.VERSION.SDK_INT >= 33
            && Permissions.targetSdk(app) >= 33;
    if (on || !grant) apply(app, setting, on);
    if (grant) grants.accept(android.Manifest.permission.POST_NOTIFICATIONS, on);
    setOp(app, setting, on);
    // The app's other processes hold the new value before any of them hears the change.
    share();
    broadcast(setting, on);
    protocol.event(
        "appSettings", new Protocol.Json().put("setting", setting.id).put("value", on).object());
    return true;
  }

  /** The value of [setting] as the app's own call reads it. */
  boolean read(Setting setting) {
    switch (setting) {
      case UNRESTRICTED_BATTERY:
        PowerManager power = app.getSystemService(PowerManager.class);
        return power != null && power.isIgnoringBatteryOptimizations(app.getPackageName());
      case EXACT_ALARMS:
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager alarms = app.getSystemService(AlarmManager.class);
        return alarms != null && alarms.canScheduleExactAlarms();
      case OVERLAY:
        return Settings.canDrawOverlays(app);
      case WRITE_SETTINGS:
        return Settings.System.canWrite(app);
      case INSTALL_UNKNOWN_APPS:
        return app.getPackageManager().canRequestPackageInstalls();
      case ALL_FILES_ACCESS:
        if (Build.VERSION.SDK_INT < 30) return true;
        try {
          return Environment.isExternalStorageManager();
        } catch (RuntimeException e) {
          // No primary volume yet (before startup has added one): the op is what it reads.
          return opAllowed(setting.op);
        }
      case FULL_SCREEN_INTENT:
        return fullScreenIntent;
      case NOTIFICATIONS:
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        return notifications != null && notifications.areNotificationsEnabled();
      default:
        throw new IllegalArgumentException(setting.id);
    }
  }

  /**
   * The app's notifications switch, without the {@code POST_NOTIFICATIONS} grant that {@code
   * areNotificationsEnabled} includes from Android 13.
   */
  static boolean notificationsSetting(Application app) {
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    if (manager == null) return false;
    Object shadow = Shadow.extract(manager);
    return shadow instanceof SimulatorShadowNotificationManager s
        ? s.settingEnabled()
        : manager.areNotificationsEnabled();
  }

  /** Every setting, as the app reads it, and each of its channels' importance. */
  public JSONObject describe() throws JSONException {
    JSONObject out = new JSONObject();
    for (Setting setting : Setting.values()) out.put(setting.id, read(setting));
    JSONObject channels = new JSONObject();
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    if (manager != null && Build.VERSION.SDK_INT >= 26) {
      for (NotificationChannel channel : manager.getNotificationChannels()) {
        channels.put(channel.getId(), importanceName(channel.getImportance()));
      }
    }
    return out.put("channels", channels).put("package", app.getPackageName());
  }

  /**
   * Sets channel [id]'s importance to [name], as the user does in its Settings screen, sending
   * {@code ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED} when it is blocked or unblocked; false
   * when it already was.
   */
  boolean setChannel(String id, String name) {
    int importance = importanceOf(name);
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    NotificationChannel channel = manager == null ? null : manager.getNotificationChannel(id);
    if (channel == null) throw new IllegalArgumentException("the app has no channel " + id);
    int was = channel.getImportance();
    if (was == importance) return false;
    channel.setImportance(importance);
    keptChannels.put(id, importance);
    // As for a setting: the other processes hold the new importance before the broadcast.
    share();
    if (Build.VERSION.SDK_INT >= 28
        && (was == NotificationManager.IMPORTANCE_NONE) != (importance == NotificationManager.IMPORTANCE_NONE)) {
      broadcaster.accept(
          new Intent(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
              .setPackage(app.getPackageName())
              .putExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID, id)
              .putExtra(
                  NotificationManager.EXTRA_BLOCKED_STATE,
                  importance == NotificationManager.IMPORTANCE_NONE));
    }
    protocol.event(
        "appSettings", new Protocol.Json().put("channel", id).put("importance", name).object());
    return true;
  }

  /** What a device sends the app when [setting] becomes [on]. */
  private void broadcast(Setting setting, boolean on) {
    String pkg = app.getPackageName();
    if (setting == Setting.EXACT_ALARMS && on && Build.VERSION.SDK_INT >= 31) {
      // Sent when the grant arrives, never when it is taken away (a device kills the app then).
      broadcaster.accept(
          new Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
              .setPackage(pkg));
    } else if (setting == Setting.NOTIFICATIONS && Build.VERSION.SDK_INT >= 28) {
      broadcaster.accept(
          new Intent(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
              .setPackage(pkg)
              .putExtra(NotificationManager.EXTRA_BLOCKED_STATE, !on));
    }
  }

  /** Sets [setting] where the app's calls read it, with no broadcast: a change, or a restore. */
  private static void apply(Application app, Setting setting, boolean on) {
    String pkg = app.getPackageName();
    switch (setting) {
      case UNRESTRICTED_BATTERY:
        {
          PowerManager power = app.getSystemService(PowerManager.class);
          ShadowPowerManager shadow = Shadow.extract(power);
          shadow.setIgnoringBatteryOptimizations(pkg, on);
          break;
        }
      case EXACT_ALARMS:
        if (Build.VERSION.SDK_INT >= 31) ShadowAlarmManager.setCanScheduleExactAlarms(on);
        break;
      case OVERLAY:
        ShadowSettings.setCanDrawOverlays(on);
        break;
      case INSTALL_UNKNOWN_APPS:
        {
          ShadowPackageManager shadow = Shadow.extract(app.getPackageManager());
          shadow.setCanRequestPackageInstalls(on);
          break;
        }
      case FULL_SCREEN_INTENT:
        fullScreenIntent = on;
        break;
      case NOTIFICATIONS:
        {
          ShadowNotificationManager shadow =
              Shadow.extract(app.getSystemService(NotificationManager.class));
          shadow.setNotificationsEnabled(on);
          break;
        }
      default:
        // WRITE_SETTINGS and ALL_FILES_ACCESS are their app op alone.
        break;
    }
  }

  /** Sets [setting]'s app op, where this platform has it ({@link Setting#hasOp}). */
  private static void setOp(Application app, Setting setting, boolean on) {
    if (!setting.hasOp()) return;
    AppOpsManager ops = app.getSystemService(AppOpsManager.class);
    if (ops == null) return;
    ShadowAppOpsManager shadow = Shadow.extract(ops);
    shadow.setMode(
        setting.op,
        Process.myUid(),
        app.getPackageName(),
        on ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_ERRORED);
  }

  private boolean opAllowed(String op) {
    AppOpsManager ops = app.getSystemService(AppOpsManager.class);
    return ops != null
        && ops.unsafeCheckOpNoThrow(op, Process.myUid(), app.getPackageName())
            == AppOpsManager.MODE_ALLOWED;
  }

  /** Keeps every setting beside a restart's snapshot of the app's data ({@code snapshotData}). */
  public void saveTo(File dir) throws IOException, JSONException {
    Files.write(
        new File(dir, SNAPSHOT_FILE).toPath(), state().toString().getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Every setting as the app reads it, and the channel importances the user set (only those: the
   * app may still change the others when it creates them): what a restart keeps and the app's other
   * processes share ({@link #applySaved}).
   */
  JSONObject state() throws JSONException {
    JSONObject saved = describe();
    saved.remove("package");
    // The switch alone: from Android 13 what the app reads also needs POST_NOTIFICATIONS, which
    // Permissions keeps, and a later grant must find the switch still on.
    saved.put(Setting.NOTIFICATIONS.id, notificationsSetting(app));
    JSONObject channels = new JSONObject();
    for (Map.Entry<String, Integer> kept : keptChannels.entrySet()) {
      channels.put(kept.getKey(), importanceName(kept.getValue()));
    }
    return saved.put("channels", channels);
  }

  /** After a change: the app's other processes (android:process) hold the same settings. */
  private void share() {
    try {
      AppProcesses.shareAppSettings(state());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * At startup, before the app's own code: write settings and all-files access denied, and
   * full-screen intents allowed when the manifest asks for {@code USE_FULL_SCREEN_INTENT}, as a
   * device installs an app (Android 14 grants that one at install); then the settings a
   * restart's snapshot kept, applied with no broadcast, as the app's new process finds them on a
   * device. A channel's importance comes back when the app creates it again, as it does on every
   * start ({@link #channelCreated}).
   */
  public static void install(Application app) {
    fullScreenIntent = requests(app, "android.permission.USE_FULL_SCREEN_INTENT");
    // Every setting's app op agrees with what the app reads: write settings and all-files access
    // denied until the user allows them, as on a device (Robolectric's app ops start allowed), and
    // the others as their own API answers at install.
    setOp(app, Setting.WRITE_SETTINGS, false);
    setOp(app, Setting.ALL_FILES_ACCESS, false);
    setOp(app, Setting.OVERLAY, Settings.canDrawOverlays(app));
    setOp(app, Setting.INSTALL_UNKNOWN_APPS, app.getPackageManager().canRequestPackageInstalls());
    setOp(app, Setting.FULL_SCREEN_INTENT, fullScreenIntent);
    AlarmManager alarms = app.getSystemService(AlarmManager.class);
    setOp(app, Setting.EXACT_ALARMS,
        Build.VERSION.SDK_INT < 31 || (alarms != null && alarms.canScheduleExactAlarms()));
    String from = System.getProperty(AppFiles.RESTORE_PROPERTY);
    if (from == null || from.isEmpty()) return;
    File file = new File(from, SNAPSHOT_FILE);
    if (!file.isFile()) return;
    try {
      applySaved(
          app,
          new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)));
    } catch (IOException | JSONException e) {
      System.err.println("compose-preview: could not read the saved app settings: " + e);
    }
  }

  /**
   * [saved] ({@link #state}) applied where the app's calls read it, with no broadcast: a restart's
   * snapshot, or the default process's settings in another of the app's processes. A channel the
   * app has already created takes its kept importance now; one it creates later, then.
   */
  static void applySaved(Application app, JSONObject saved) throws JSONException {
    for (Setting setting : Setting.values()) {
      if (!saved.has(setting.id)) continue;
      boolean on = saved.getBoolean(setting.id);
      apply(app, setting, on);
      setOp(app, setting, on);
    }
    JSONObject channels = saved.optJSONObject("channels");
    if (channels == null) return;
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    for (Iterator<String> it = channels.keys(); it.hasNext(); ) {
      String id = it.next();
      int importance = importanceOf(channels.getString(id));
      keptChannels.put(id, importance);
      NotificationChannel channel =
          manager == null || Build.VERSION.SDK_INT < 26 ? null : manager.getNotificationChannel(id);
      if (channel != null) channel.setImportance(importance);
    }
  }

  /** Whether the app's manifest asks for [permission]. */
  private static boolean requests(Application app, String permission) {
    try {
      String[] requested =
          app.getPackageManager()
              .getPackageInfo(app.getPackageName(), PackageManager.GET_PERMISSIONS)
              .requestedPermissions;
      if (requested != null) for (String name : requested) if (permission.equals(name)) return true;
    } catch (PackageManager.NameNotFoundException e) {
      // The app is always installed; an app that is not asks for nothing.
    }
    return false;
  }

  /** The setting an app op names (`SYSTEM_ALERT_WINDOW`, `android:write_settings`), or null. */
  public static Setting forOp(String op) {
    if (op == null || op.isEmpty()) return null;
    String name = op.contains(":") ? op : "android:" + op;
    return Setting.byOp(name.toLowerCase(Locale.ROOT));
  }

  private static String ids() {
    Map<String, Boolean> names = new LinkedHashMap<>();
    for (Setting setting : Setting.values()) names.put(setting.id, true);
    return String.join(", ", names.keySet());
  }

  private static int importanceOf(String name) {
    for (int i = 0; i < IMPORTANCE.length; i++) {
      if (IMPORTANCE[i].equals(name)) return i;
    }
    throw new IllegalArgumentException(
        "a channel's importance is none, min, low, default or high, not " + name);
  }

  private static String importanceName(int importance) {
    return importance >= 0 && importance < IMPORTANCE.length
        ? IMPORTANCE[importance]
        : Integer.toString(importance);
  }
}
