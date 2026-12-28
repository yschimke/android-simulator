package ee.schimke.composeai.simulator

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import de.infix.testBalloon.integration.robolectric.RobolectricTestSuiteContent
import ee.schimke.composeai.simulator.AppSettings.Setting
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

private class SettingsFixture {
  val app: Application = RuntimeEnvironment.getApplication()
  val broadcasts = mutableListOf<Intent>()
  val events = mutableListOf<JSONObject>()
  val settings: AppSettings

  val power: PowerManager = app.getSystemService(PowerManager::class.java)
  val alarms: AlarmManager = app.getSystemService(AlarmManager::class.java)
  val notifications: NotificationManager = app.getSystemService(NotificationManager::class.java)

  init {
    val protocol = Protocol.create()
    protocol.addListener { events.add(it) }
    settings = AppSettings(app, protocol) { broadcasts.add(it) }
  }

  fun op(op: String): Int =
    app
      .getSystemService(AppOpsManager::class.java)
      .unsafeCheckOpNoThrow(op, Process.myUid(), app.packageName)

  /**
   * Every setting switched to [value], from the other: setting the value it has changes nothing.
   */
  fun switchAll(value: Boolean) {
    setAll(!value)
    setAll(value)
  }

  fun setAll(value: Boolean) {
    for (setting in Setting.values()) settings.set(setting, value)
  }

  fun close() {
    System.clearProperty(AppFiles.RESTORE_PROPERTY)
    AppSettings.forgetChannels()
    Permissions.apkTargetSdk = 0
    // Static in Robolectric's shadow, and not reset between tests as of 4.19-beta-1.
    shadowOf(app.packageManager).setCanRequestPackageInstalls(false)
  }
}

private const val POST = Manifest.permission.POST_NOTIFICATIONS

internal class AppSettingsTests :
  RobolectricTestSuiteContent({
    testFixture { SettingsFixture() } closeWith
      {
        close()
      } asContextForEach
      {
        for (on in listOf(true, false)) {
          testSuite("switched ${if (on) "on" else "off"}, the app's own call reads it") {
            val mode = if (on) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_ERRORED
            val calls: Map<String, SettingsFixture.() -> Boolean> =
              mapOf(
                "isIgnoringBatteryOptimizations" to
                  {
                    power.isIgnoringBatteryOptimizations(app.packageName)
                  },
                "canScheduleExactAlarms" to { alarms.canScheduleExactAlarms() },
                "canDrawOverlays" to { Settings.canDrawOverlays(app) },
                "System.canWrite" to { Settings.System.canWrite(app) },
                "canRequestPackageInstalls" to { app.packageManager.canRequestPackageInstalls() },
                "canUseFullScreenIntent" to { notifications.canUseFullScreenIntent() },
                "areNotificationsEnabled" to { notifications.areNotificationsEnabled() },
              )
            for ((name, call) in calls) {
              test(name) {
                switchAll(on)
                assertEquals(on, call())
              }
            }
            for (op in
              listOf(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                AppOpsManager.OPSTR_WRITE_SETTINGS,
                "android:manage_external_storage",
                "android:schedule_exact_alarm",
              )) {
              test("app op $op") {
                switchAll(on)
                assertEquals(mode, op(op))
              }
            }
            for (setting in Setting.values()) {
              test("setting ${setting.id}") {
                switchAll(on)
                assertEquals(on, settings.read(setting))
              }
            }
          }
        }

        testSuite("notifications") {
          test("are off while POST_NOTIFICATIONS is denied") {
            // An APK targeting Android 13 or later, which a device gates on the grant.
            Permissions.apkTargetSdk = 35
            settings.set(Setting.NOTIFICATIONS, true)
            assertTrue(notifications.areNotificationsEnabled())

            // A device answers false until the app is granted POST_NOTIFICATIONS, so an app that
            // checks before asking does ask.
            shadowOf(app).denyPermissions(POST)
            assertFalse(notifications.areNotificationsEnabled())

            shadowOf(app).grantPermissions(POST)
            assertTrue(notifications.areNotificationsEnabled())

            // The app's switch in Settings is the grant itself.
            settings.set(Setting.NOTIFICATIONS, false)
            assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(POST))
            assertFalse(notifications.areNotificationsEnabled())

            // So granting it again turns notifications back on.
            shadowOf(app).grantPermissions(POST)
            assertTrue(notifications.areNotificationsEnabled())
          }

          test("a saved switch survives a denied permission") {
            Permissions.apkTargetSdk = 35
            settings.set(Setting.NOTIFICATIONS, true)
            shadowOf(app).denyPermissions(POST)
            assertFalse(notifications.areNotificationsEnabled())

            // A restart keeps the switch, not the switch and the grant together.
            val saved = settings.state()
            assertTrue(saved.getBoolean(Setting.NOTIFICATIONS.id))
            AppSettings.applySaved(app, saved)

            // So a later grant turns notifications on.
            shadowOf(app).grantPermissions(POST)
            assertTrue(notifications.areNotificationsEnabled())
          }

          test("the switch keeps the permission model in step") {
            Permissions.apkTargetSdk = 35
            val permissions = Permissions(app, Protocol.create()) { _, _, _, _ -> }
            settings.grantsThrough(permissions)
            permissions.command(JSONObject().put("deny", POST))

            settings.set(Setting.NOTIFICATIONS, true)
            // A later permissions command syncs the model back onto the grants: the switch must
            // stick.
            permissions.command(JSONObject().put("policy", "ask"))
            assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(POST))

            settings.set(Setting.NOTIFICATIONS, false)
            permissions.command(JSONObject().put("policy", "grant"))
            assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(POST))
          }

          test("blocking them is broadcast with its state") {
            settings.set(Setting.NOTIFICATIONS, true)
            broadcasts.clear()

            settings.set(Setting.NOTIFICATIONS, false)

            val blocked = broadcasts[0]
            assertEquals(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED, blocked.action)
            assertTrue(blocked.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, false))
          }

          test("a channel blocked in Settings reads as blocked") {
            notifications.createNotificationChannel(
              NotificationChannel("news", "News", NotificationManager.IMPORTANCE_DEFAULT),
            )

            val reply =
              settings.command(JSONObject().put("channels", JSONObject().put("news", "none")))

            assertEquals(
              NotificationManager.IMPORTANCE_NONE,
              notifications.getNotificationChannel("news").importance,
            )
            assertEquals("none", reply.getJSONObject("channels").getString("news"))
            val intent = broadcasts.last()
            assertEquals(
              NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED,
              intent.action,
            )
            assertEquals(
              "news",
              intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID),
            )
            assertTrue(intent.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, false))
          }
        }

        test("an exact alarm grant is broadcast and its revocation is not") {
          settings.set(Setting.EXACT_ALARMS, false)
          broadcasts.clear()

          settings.set(Setting.EXACT_ALARMS, true)
          settings.set(Setting.EXACT_ALARMS, false)

          assertEquals(1, broadcasts.size)
          assertEquals(
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            broadcasts[0].action,
          )
          assertEquals(app.packageName, broadcasts[0].getPackage())
        }

        test("a change is an event and setting the same value is none") {
          settings.set(Setting.OVERLAY, false)
          events.clear()

          assertTrue(settings.set(Setting.OVERLAY, true))
          assertFalse(settings.set(Setting.OVERLAY, true))

          assertEquals(1, events.size)
          assertEquals("appSettings", events[0].getString("event"))
          assertEquals("overlay", events[0].getString("setting"))
          assertTrue(events[0].getBoolean("value"))
        }

        test("the command sets and reports what changed") {
          settings.set(Setting.UNRESTRICTED_BATTERY, false)

          val reply =
            settings.command(
              JSONObject().put("set", JSONObject().put("unrestrictedBattery", true)),
            )

          assertTrue(reply.getBoolean("unrestrictedBattery"))
          assertTrue(reply.getJSONObject("changed").getBoolean("unrestrictedBattery"))
          assertEquals(app.packageName, reply.getString("package"))
          assertFailsWith<IllegalArgumentException> {
            settings.command(JSONObject().put("set", JSONObject().put("bogus", true)))
          }
          assertFailsWith<IllegalArgumentException> {
            settings.command(JSONObject().put("channels", JSONObject().put("x", "none")))
          }
        }

        testSuite("a restart") {
          for (setting in Setting.values()) {
            test("keeps ${setting.id}") {
              val dir = Files.createTempDirectory("snapshot").toFile()
              setAll(true)
              settings.saveTo(dir)
              setAll(false)
              broadcasts.clear()

              System.setProperty(AppFiles.RESTORE_PROPERTY, dir.path)
              AppSettings.install(app)

              assertTrue(settings.read(setting))
              assertTrue(broadcasts.isEmpty(), "a restore broadcasts nothing")
            }
          }

          test("keeps a channel the user blocked when the app creates it again") {
            fun create(id: String, name: String, importance: Int) =
              notifications.createNotificationChannel(NotificationChannel(id, name, importance))
            create("alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH)
            create("other", "Other", NotificationManager.IMPORTANCE_HIGH)
            settings.command(JSONObject().put("channels", JSONObject().put("alerts", "none")))
            val dir = Files.createTempDirectory("snapshot").toFile()
            settings.saveTo(dir)
            // The restarted app's process: nothing kept in memory, the channel created as on every
            // start.
            AppSettings.forgetChannels()
            notifications.deleteNotificationChannel("alerts")

            System.setProperty(AppFiles.RESTORE_PROPERTY, dir.path)
            AppSettings.install(app)
            create("alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH)

            assertEquals(
              NotificationManager.IMPORTANCE_NONE,
              notifications.getNotificationChannel("alerts").importance,
            )
            // A channel the user left alone, there before the restart, takes what the app asks for
            // now.
            notifications.deleteNotificationChannel("other")
            create("other", "Other", NotificationManager.IMPORTANCE_LOW)
            assertEquals(
              NotificationManager.IMPORTANCE_LOW,
              notifications.getNotificationChannel("other").importance,
            )
          }
        }

        testSuite("at install") {
          test("an app starts without what a device denies") {
            AppSettings.install(app)

            assertFalse(Settings.System.canWrite(app))
            assertFalse(settings.read(Setting.ALL_FILES_ACCESS))
            assertFalse(settings.read(Setting.OVERLAY))
            assertFalse(settings.read(Setting.INSTALL_UNKNOWN_APPS))
            assertFalse(settings.read(Setting.UNRESTRICTED_BATTERY))
            assertFalse(
              settings.read(Setting.FULL_SCREEN_INTENT),
              "no USE_FULL_SCREEN_INTENT in its manifest",
            )
          }

          // Each app op agrees with what its setting reads, so either check gives the same answer.
          for (setting in Setting.values().filter { it.hasOp() }) {
            test("the app op of ${setting.id} agrees with its setting") {
              AppSettings.install(app)
              val expected =
                if (settings.read(setting)) AppOpsManager.MODE_ALLOWED
                else AppOpsManager.MODE_ERRORED
              assertEquals(expected, op(setting.op))
            }
          }
        }

        test("an app op names its setting") {
          assertEquals(Setting.OVERLAY, AppSettings.forOp("SYSTEM_ALERT_WINDOW"))
          assertEquals(Setting.WRITE_SETTINGS, AppSettings.forOp("android:write_settings"))
          assertEquals(Setting.ALL_FILES_ACCESS, AppSettings.forOp("MANAGE_EXTERNAL_STORAGE"))
          assertNull(AppSettings.forOp("CAMERA"))
        }
      }
  })

internal class AppSettingsWithoutNewerAppOpsTests :
  RobolectricTestSuiteContent({
    test("install and every setting work without the newer app ops") {
      val app = RuntimeEnvironment.getApplication()
      AppSettings.install(app)
      val settings = AppSettings(app, Protocol.create()) {}

      for (setting in Setting.values()) settings.set(setting, true)
      for (setting in Setting.values()) assertTrue(settings.read(setting), setting.id)
      for (setting in Setting.values()) settings.set(setting, false)
      assertFalse(settings.read(Setting.OVERLAY))
    }
  })
