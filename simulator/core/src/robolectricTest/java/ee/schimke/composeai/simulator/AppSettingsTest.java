package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowNotificationManager;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The app's settings ({@link AppSettings}): each one read back through the call an app makes, the
 * broadcasts a device sends when one changes, and a restart's snapshot.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowNotificationManager.class)
public class AppSettingsTest {

  private Application app;
  private final List<Intent> broadcasts = new ArrayList<>();
  private final List<JSONObject> events = new ArrayList<>();
  private AppSettings settings;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    Protocol protocol = Protocol.create();
    protocol.addListener(events::add);
    settings = new AppSettings(app, protocol, broadcasts::add);
  }

  @AfterEach
  public void tearDown() {
    System.clearProperty(AppFiles.RESTORE_PROPERTY);
    AppSettings.forgetChannels();
    Permissions.apkTargetSdk = 0;
  }

  private int op(String op) {
    return app.getSystemService(AppOpsManager.class)
        .unsafeCheckOpNoThrow(op, Process.myUid(), app.getPackageName());
  }

  @Test
  public void eachSettingIsWhatTheAppsOwnCallReads() {
    PowerManager power = app.getSystemService(PowerManager.class);
    AlarmManager alarms = app.getSystemService(AlarmManager.class);
    NotificationManager notifications = app.getSystemService(NotificationManager.class);
    String pkg = app.getPackageName();

    for (boolean on : new boolean[] {true, false}) {
      for (AppSettings.Setting setting : AppSettings.Setting.values()) settings.set(setting, on);

      assertEquals(on, power.isIgnoringBatteryOptimizations(pkg));
      assertEquals(on, alarms.canScheduleExactAlarms());
      assertEquals(on, Settings.canDrawOverlays(app));
      assertEquals(on, Settings.System.canWrite(app));
      assertEquals(on, app.getPackageManager().canRequestPackageInstalls());
      assertEquals(on, notifications.canUseFullScreenIntent());
      assertEquals(on, notifications.areNotificationsEnabled());
      int mode = on ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_ERRORED;
      assertEquals(mode, op(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW));
      assertEquals(mode, op(AppOpsManager.OPSTR_WRITE_SETTINGS));
      assertEquals(mode, op("android:manage_external_storage"));
      assertEquals(mode, op("android:schedule_exact_alarm"));
      for (AppSettings.Setting setting : AppSettings.Setting.values()) {
        assertEquals(setting.id, on, settings.read(setting));
      }
    }
  }

  @Test
  public void notificationsAreOffWhilePostNotificationsIsDenied() {
    // An APK targeting Android 13 or later, which a device gates on the grant.
    Permissions.apkTargetSdk = 35;
    NotificationManager notifications = app.getSystemService(NotificationManager.class);
    org.robolectric.shadows.ShadowApplication shadowApp =
        org.robolectric.Shadows.shadowOf(app);
    settings.set(AppSettings.Setting.NOTIFICATIONS, true);
    assertTrue(notifications.areNotificationsEnabled());

    // A device answers false until the app is granted POST_NOTIFICATIONS, so an app that checks
    // before asking does ask.
    shadowApp.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    assertFalse(notifications.areNotificationsEnabled());

    shadowApp.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    assertTrue(notifications.areNotificationsEnabled());

    // The app's switch in Settings is the grant itself.
    settings.set(AppSettings.Setting.NOTIFICATIONS, false);
    assertEquals(
        android.content.pm.PackageManager.PERMISSION_DENIED,
        app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS));
    assertFalse(notifications.areNotificationsEnabled());

    // So granting it again turns notifications back on.
    shadowApp.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    assertTrue(notifications.areNotificationsEnabled());
  }

  @Test
  public void aSavedNotificationsSwitchSurvivesADeniedPermission() throws Exception {
    Permissions.apkTargetSdk = 35;
    String post = android.Manifest.permission.POST_NOTIFICATIONS;
    NotificationManager notifications = app.getSystemService(NotificationManager.class);
    org.robolectric.shadows.ShadowApplication shadowApp = org.robolectric.Shadows.shadowOf(app);
    settings.set(AppSettings.Setting.NOTIFICATIONS, true);
    shadowApp.denyPermissions(post);
    assertFalse(notifications.areNotificationsEnabled());

    // A restart keeps the switch, not the switch and the grant together.
    org.json.JSONObject saved = settings.state();
    assertTrue(saved.getBoolean(AppSettings.Setting.NOTIFICATIONS.id));
    AppSettings.applySaved(app, saved);

    // So a later grant turns notifications on.
    shadowApp.grantPermissions(post);
    assertTrue(notifications.areNotificationsEnabled());
  }

  @Test
  public void theNotificationsSwitchKeepsThePermissionModelInStep() throws Exception {
    Permissions.apkTargetSdk = 35;
    Permissions permissions =
        new Permissions(app, Protocol.create(), (activity, code, names, results) -> {});
    settings.grantsThrough(permissions);
    String post = android.Manifest.permission.POST_NOTIFICATIONS;
    permissions.command(new JSONObject().put("deny", post));

    settings.set(AppSettings.Setting.NOTIFICATIONS, true);
    // A later permissions command syncs the model back onto the grants: the switch must stick.
    permissions.command(new JSONObject().put("policy", "ask"));
    assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(post));

    settings.set(AppSettings.Setting.NOTIFICATIONS, false);
    permissions.command(new JSONObject().put("policy", "grant"));
    assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED, app.checkSelfPermission(post));
  }

  @Test
  public void anExactAlarmGrantIsBroadcastAndItsRevocationIsNot() {
    settings.set(AppSettings.Setting.EXACT_ALARMS, false);
    broadcasts.clear();

    settings.set(AppSettings.Setting.EXACT_ALARMS, true);
    settings.set(AppSettings.Setting.EXACT_ALARMS, false);

    assertEquals(1, broadcasts.size());
    assertEquals(
        AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        broadcasts.get(0).getAction());
    assertEquals(app.getPackageName(), broadcasts.get(0).getPackage());
  }

  @Test
  public void blockingNotificationsIsBroadcastWithItsState() {
    settings.set(AppSettings.Setting.NOTIFICATIONS, true);
    broadcasts.clear();

    settings.set(AppSettings.Setting.NOTIFICATIONS, false);

    Intent blocked = broadcasts.get(0);
    assertEquals(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED, blocked.getAction());
    assertTrue(blocked.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, false));
  }

  @Test
  public void aChangeIsAnEventAndSettingTheSameValueIsNone() throws Exception {
    settings.set(AppSettings.Setting.OVERLAY, false);
    events.clear();

    assertTrue(settings.set(AppSettings.Setting.OVERLAY, true));
    assertFalse(settings.set(AppSettings.Setting.OVERLAY, true));

    assertEquals(1, events.size());
    assertEquals("appSettings", events.get(0).getString("event"));
    assertEquals("overlay", events.get(0).getString("setting"));
    assertTrue(events.get(0).getBoolean("value"));
  }

  @Test
  public void aChannelBlockedInSettingsReadsAsBlocked() throws Exception {
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    manager.createNotificationChannel(
        new NotificationChannel("news", "News", NotificationManager.IMPORTANCE_DEFAULT));

    JSONObject reply =
        settings.command(new JSONObject().put("channels", new JSONObject().put("news", "none")));

    assertEquals(
        NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel("news").getImportance());
    assertEquals("none", reply.getJSONObject("channels").getString("news"));
    Intent intent = broadcasts.get(broadcasts.size() - 1);
    assertEquals(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED, intent.getAction());
    assertEquals("news", intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID));
    assertTrue(intent.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, false));
  }

  @Test
  public void theCommandSetsAndReportsWhatChanged() throws Exception {
    settings.set(AppSettings.Setting.UNRESTRICTED_BATTERY, false);

    JSONObject reply =
        settings.command(
            new JSONObject().put("set", new JSONObject().put("unrestrictedBattery", true)));

    assertTrue(reply.getBoolean("unrestrictedBattery"));
    assertTrue(reply.getJSONObject("changed").getBoolean("unrestrictedBattery"));
    assertEquals(app.getPackageName(), reply.getString("package"));
    assertThrows(
        IllegalArgumentException.class,
        () -> settings.command(new JSONObject().put("set", new JSONObject().put("bogus", true))));
    assertThrows(
        IllegalArgumentException.class,
        () -> settings.command(new JSONObject().put("channels", new JSONObject().put("x", "none"))));
  }

  @Test
  public void aRestartKeepsEverySetting() throws Exception {
    File dir = Files.createTempDirectory("snapshot").toFile();
    for (AppSettings.Setting setting : AppSettings.Setting.values()) settings.set(setting, true);
    settings.saveTo(dir);
    for (AppSettings.Setting setting : AppSettings.Setting.values()) settings.set(setting, false);
    broadcasts.clear();

    System.setProperty(AppFiles.RESTORE_PROPERTY, dir.getPath());
    AppSettings.install(app);

    for (AppSettings.Setting setting : AppSettings.Setting.values()) {
      assertTrue(setting.id, settings.read(setting));
    }
    assertTrue("a restore broadcasts nothing", broadcasts.isEmpty());
  }

  @Test
  public void aRestartKeepsAChannelTheUserBlockedWhenTheAppCreatesItAgain() throws Exception {
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    manager.createNotificationChannel(
        new NotificationChannel("alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH));
    manager.createNotificationChannel(
        new NotificationChannel("other", "Other", NotificationManager.IMPORTANCE_HIGH));
    settings.command(new JSONObject().put("channels", new JSONObject().put("alerts", "none")));
    File dir = Files.createTempDirectory("snapshot").toFile();
    settings.saveTo(dir);
    // The restarted app's process: nothing kept in memory, the channel created as on every start.
    AppSettings.forgetChannels();
    manager.deleteNotificationChannel("alerts");

    System.setProperty(AppFiles.RESTORE_PROPERTY, dir.getPath());
    AppSettings.install(app);
    manager.createNotificationChannel(
        new NotificationChannel("alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH));

    assertEquals(
        NotificationManager.IMPORTANCE_NONE,
        manager.getNotificationChannel("alerts").getImportance());
    // A channel the user left alone, there before the restart, takes what the app asks for now.
    manager.deleteNotificationChannel("other");
    manager.createNotificationChannel(
        new NotificationChannel("other", "Other", NotificationManager.IMPORTANCE_LOW));
    assertEquals(
        NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel("other").getImportance());
  }

  @Test
  public void anAppStartsWithoutWhatADeviceDeniesAtInstall() {
    AppSettings.install(app);

    assertFalse(Settings.System.canWrite(app));
    assertFalse(settings.read(AppSettings.Setting.ALL_FILES_ACCESS));
    assertFalse(settings.read(AppSettings.Setting.OVERLAY));
    assertFalse(settings.read(AppSettings.Setting.INSTALL_UNKNOWN_APPS));
    assertFalse(settings.read(AppSettings.Setting.UNRESTRICTED_BATTERY));
    assertFalse("no USE_FULL_SCREEN_INTENT in its manifest", settings.read(AppSettings.Setting.FULL_SCREEN_INTENT));
    // Each app op agrees with what its setting reads, so either check gives the same answer.
    for (AppSettings.Setting setting : AppSettings.Setting.values()) {
      if (!setting.hasOp()) continue;
      int expected = settings.read(setting) ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_ERRORED;
      assertEquals(setting.id, expected, op(setting.op));
    }
  }

  @Test
  public void anAppOpNamesItsSetting() {
    assertEquals(AppSettings.Setting.OVERLAY, AppSettings.forOp("SYSTEM_ALERT_WINDOW"));
    assertEquals(AppSettings.Setting.WRITE_SETTINGS, AppSettings.forOp("android:write_settings"));
    assertEquals(AppSettings.Setting.ALL_FILES_ACCESS, AppSettings.forOp("MANAGE_EXTERNAL_STORAGE"));
    assertEquals(null, AppSettings.forOp("CAMERA"));
  }
}
