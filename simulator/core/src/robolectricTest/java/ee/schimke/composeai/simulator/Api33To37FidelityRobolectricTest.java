package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.MissingForegroundServiceTypeException;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Telephony;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAudioManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothAdapter;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothGatt;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowContextImpl;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowJobScheduler;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowPendingIntent;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSensorManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowService;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;

/** Robolectric fidelity tests spanning Android 13 (API 33) through Android 17 (API 37). */
@ExtendWith(RobolectricExtension.class)
public class Api33To37FidelityRobolectricTest {

  @AfterEach
  public void tearDown() {
    AppFocus.set(true);
    SimulatorShadowService.clearAll();
    SimulatorClock.setOverride(null);
  }

  public static class TestService extends Service {
    int lastTimeoutType = -1;

    @Override
    public IBinder onBind(Intent intent) {
      return null;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
      lastTimeoutType = fgsType;
    }
  }

  private static void setFgsType(ServiceInfo info, int type) {
    org.robolectric.util.ReflectionHelpers.setField(info, "mForegroundServiceType", type);
  }

  @Test
  @Config(sdk = 33, shadows = {SimulatorShadowBluetoothAdapter.class})
  public void api33BluetoothEnableDisableReturnFalseAndCallNotificationExempt() {
    Application app = RuntimeEnvironment.getApplication();
    app.getApplicationInfo().targetSdkVersion = 33;

    BluetoothAdapter adapter =
        app.getSystemService(BluetoothManager.class).getAdapter();
    assertFalse(adapter.enable());
    assertFalse(adapter.disable());

    Notification callNotification =
        new Notification.Builder(app, "calls").setCategory(Notification.CATEGORY_CALL).build();
    assertTrue(NotificationStream.isCallNotification(callNotification));

    // API 33: FGS notification is dismissible when unlocked, plain ongoing is not.
    assertTrue(
        NotificationStream.canDismiss(
            Notification.FLAG_FOREGROUND_SERVICE | Notification.FLAG_ONGOING_EVENT,
            false,
            false,
            33,
            false,
            false));
    assertFalse(
        NotificationStream.canDismiss(
            Notification.FLAG_ONGOING_EVENT, false, false, 33, false, false));
  }

  @Test
  @Config(
      sdk = 34,
      shadows = {
        SimulatorShadowContextImpl.class,
        SimulatorShadowPendingIntent.class,
        SimulatorShadowJobScheduler.class,
        SimulatorShadowBluetoothAdapter.class,
        SimulatorShadowBluetoothGatt.class,
        SimulatorShadowService.class
      })
  public void api34RuntimeEnforcementCoversReceiversPendingIntentsJobsBluetoothAndFgs()
      throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    app.getApplicationInfo().targetSdkVersion = 34;
    ShadowApplication shadowApp = Shadows.shadowOf(app);

    // 1. Dynamic receiver export flags.
    BroadcastReceiver receiver =
        new BroadcastReceiver() {
          @Override
          public void onReceive(Context context, Intent intent) {}
        };
    assertThrows(
        SecurityException.class,
        () -> app.registerReceiver(receiver, new IntentFilter("com.example.CUSTOM")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            app.registerReceiver(
                receiver,
                new IntentFilter("com.example.CUSTOM"),
                Context.RECEIVER_EXPORTED | Context.RECEIVER_NOT_EXPORTED));
    // Protected system broadcasts and null receiver (sticky read) are exempt.
    app.registerReceiver(receiver, new IntentFilter(Intent.ACTION_TIME_CHANGED));
    app.unregisterReceiver(receiver);
    app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));

    // 2. Mutable PendingIntent with implicit intent throws IllegalArgumentException.
    Intent implicit = new Intent("com.example.IMPLICIT");
    assertThrows(
        IllegalArgumentException.class,
        () -> PendingIntent.getBroadcast(app, 1, implicit, PendingIntent.FLAG_MUTABLE));
    PendingIntent.getBroadcast(
        app,
        2,
        implicit,
        PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT);
    PendingIntent.getBroadcast(app, 3, implicit, PendingIntent.FLAG_IMMUTABLE);
    PendingIntent.getBroadcast(
        app, 4, new Intent("com.example.EXPLICIT").setPackage(app.getPackageName()), PendingIntent.FLAG_MUTABLE);

    // 3. JobScheduler network constraint requires ACCESS_NETWORK_STATE.
    JobScheduler js = app.getSystemService(JobScheduler.class);
    JobInfo networkJob =
        new JobInfo.Builder(1, new ComponentName(app, TestService.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build();
    assertThrows(SecurityException.class, () -> js.schedule(networkJob));
    shadowApp.grantPermissions(Manifest.permission.ACCESS_NETWORK_STATE);
    assertEquals(JobScheduler.RESULT_SUCCESS, js.schedule(networkJob));

    // 4. BluetoothAdapter.getProfileConnectionState requires BLUETOOTH_CONNECT.
    BluetoothAdapter adapter = app.getSystemService(BluetoothManager.class).getAdapter();
    assertThrows(
        SecurityException.class, () -> adapter.getProfileConnectionState(BluetoothProfile.A2DP));
    shadowApp.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT);
    adapter.getProfileConnectionState(BluetoothProfile.A2DP);

    // 5. BluetoothGatt.requestMtu negotiates 517 on first call and ignores subsequent values.
    BluetoothDevice device = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF");
    AtomicInteger reportedMtu = new AtomicInteger();
    BluetoothGatt gatt =
        device.connectGatt(
            app,
            false,
            new BluetoothGattCallback() {
              @Override
              public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
                reportedMtu.set(mtu);
              }
            });
    assertTrue(gatt.requestMtu(128));
    assertEquals(517, reportedMtu.get());
    assertTrue(gatt.requestMtu(64));
    assertEquals(517, reportedMtu.get());

    // 6. Foreground service type and permission enforcement.
    ShadowPackageManager spm = Shadows.shadowOf(app.getPackageManager());
    ServiceInfo svcInfo = new ServiceInfo();
    svcInfo.packageName = app.getPackageName();
    svcInfo.name = TestService.class.getName();
    setFgsType(svcInfo, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE);
    spm.addOrUpdateService(svcInfo);
    TestService svc = Robolectric.buildService(TestService.class).create().get();
    Notification n = new Notification.Builder(app, "fgs").build();
    assertThrows(MissingForegroundServiceTypeException.class, () -> svc.startForeground(1, n));

    setFgsType(svcInfo, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    spm.addOrUpdateService(svcInfo);
    assertThrows(
        SecurityException.class,
        () -> svc.startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC));
    shadowApp.grantPermissions("android.permission.FOREGROUND_SERVICE_DATA_SYNC");
    svc.startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    assertTrue(SimulatorShadowService.hasActiveForegroundService());
    svc.stopForeground(Service.STOP_FOREGROUND_REMOVE);
    assertFalse(SimulatorShadowService.hasActiveForegroundService());

    // 7. Ongoing notification dismissal rules on API 34.
    assertTrue(
        NotificationStream.canDismiss(Notification.FLAG_ONGOING_EVENT, false, false, 34, false, false));
    assertFalse(
        NotificationStream.canDismiss(Notification.FLAG_ONGOING_EVENT, false, false, 34, true, false));
    assertFalse(
        NotificationStream.canDismiss(Notification.FLAG_ONGOING_EVENT, false, false, 34, false, true));
    assertFalse(
        NotificationStream.canDismiss(Notification.FLAG_ONGOING_EVENT, true, false, 34, false, false));
  }

  @Test
  @Config(
      sdk = 35,
      shadows = {
        SimulatorShadowAudioManager.class,
        SimulatorShadowService.class,
        SimulatorShadowPendingIntent.class
      })
  public void api35AudioFocusBackgroundRestrictionBootFgsTimeoutAndPendingIntentCancel() {
    Application app = RuntimeEnvironment.getApplication();
    app.getApplicationInfo().targetSdkVersion = 35;
    ShadowApplication shadowApp = Shadows.shadowOf(app);
    AudioManager audio = app.getSystemService(AudioManager.class);

    // Background without FGS: audio focus denied.
    AppFocus.set(false);
    assertEquals(
        AudioManager.AUDIOFOCUS_REQUEST_FAILED,
        audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN));

    // Active FGS allows background audio focus.
    ShadowPackageManager spm = Shadows.shadowOf(app.getPackageManager());
    ServiceInfo svcInfo = new ServiceInfo();
    svcInfo.packageName = app.getPackageName();
    svcInfo.name = TestService.class.getName();
    setFgsType(svcInfo, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    spm.addOrUpdateService(svcInfo);
    shadowApp.grantPermissions("android.permission.FOREGROUND_SERVICE_DATA_SYNC");

    TestService svc = Robolectric.buildService(TestService.class).create().get();
    Notification n = new Notification.Builder(app, "fgs").build();

    // Starting dataSync FGS during BOOT_COMPLETED throws ForegroundServiceStartNotAllowedException.
    SimulatorShadowService.enterBootCompleted();
    try {
      assertThrows(
          ForegroundServiceStartNotAllowedException.class,
          () -> svc.startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC));
    } finally {
      SimulatorShadowService.exitBootCompleted();
    }

    svc.startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    assertEquals(
        AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
        audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN));

    // 6-hour timeout invokes Service.onTimeout(startId, fgsType).
    SimulatorShadowService.checkTimeouts(
        SystemClock.elapsedRealtime() + SimulatorShadowService.DATA_SYNC_TIMEOUT_MS + 1);
    assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, svc.lastTimeoutType);

    // Force-stop cancels PendingIntents.
    PendingIntent pi =
        PendingIntent.getBroadcast(
            app, 10, new Intent("com.example.ACT").setPackage(app.getPackageName()), PendingIntent.FLAG_IMMUTABLE);
    assertFalse(Shadows.shadowOf(pi).isCanceled());
    SimulatorShadowPendingIntent.cancelAll();
    assertTrue(Shadows.shadowOf(pi).isCanceled());
  }

  @Test
  @Config(sdk = 35, shadows = {SimulatorShadowSensorManager.class})
  public void api36HeartRateSensorRequiresHealthReadHeartRateOnTargetSdk36() {
    int originalSdk = android.os.Build.VERSION.SDK_INT;
    org.robolectric.util.ReflectionHelpers.setStaticField(
        android.os.Build.VERSION.class, "SDK_INT", 36);
    try {
      Application app = RuntimeEnvironment.getApplication();
      app.getApplicationInfo().targetSdkVersion = 36;
      ShadowApplication shadowApp = Shadows.shadowOf(app);

      SensorManager sm = app.getSystemService(SensorManager.class);
      ShadowSensorManager ssm = Shadows.shadowOf(sm);
      Sensor hr = ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE);
      ssm.addSensor(hr);
      SensorEventListener listener =
          new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {}

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
          };

      // Only BODY_SENSORS is no longer sufficient on targetSdk 36+.
      shadowApp.grantPermissions(Manifest.permission.BODY_SENSORS);
      assertFalse(sm.registerListener(listener, hr, SensorManager.SENSOR_DELAY_NORMAL));

      // Granular READ_HEART_RATE succeeds.
      shadowApp.grantPermissions("android.permission.health.READ_HEART_RATE");
      assertTrue(sm.registerListener(listener, hr, SensorManager.SENSOR_DELAY_NORMAL));

      // Adaptive layout large-screen orientation rules (API 36 & 37).
      int categoryUndefined = android.content.pm.ApplicationInfo.CATEGORY_UNDEFINED;
      int categoryGame = android.content.pm.ApplicationInfo.CATEGORY_GAME;
      assertFalse(
          ee.schimke.composeai.simulator.shadows.SimulatorShadowActivity.shouldIgnoreOrientation(
              35, 35, 600, categoryUndefined, false));
      assertFalse(
          ee.schimke.composeai.simulator.shadows.SimulatorShadowActivity.shouldIgnoreOrientation(
              36, 36, 411, categoryUndefined, false));
      assertTrue(
          ee.schimke.composeai.simulator.shadows.SimulatorShadowActivity.shouldIgnoreOrientation(
              36, 36, 600, categoryUndefined, false));
      assertFalse(
          ee.schimke.composeai.simulator.shadows.SimulatorShadowActivity.shouldIgnoreOrientation(
              36, 36, 600, categoryGame, false));
      assertFalse(
          ee.schimke.composeai.simulator.shadows.SimulatorShadowActivity.shouldIgnoreOrientation(
              36, 36, 600, categoryUndefined, true));
      assertTrue(
          ee.schimke.composeai.simulator.shadows.SimulatorShadowActivity.shouldIgnoreOrientation(
              37, 37, 600, categoryUndefined, true));
    } finally {
      org.robolectric.util.ReflectionHelpers.setStaticField(
          android.os.Build.VERSION.class, "SDK_INT", originalSdk);
    }
  }

  @Test
  @Config(sdk = 35)
  public void api37LocalNetworkSocketEnforcementAndSmsOtpDelayWorkOnSdk37() throws Exception {
    int originalSdk = android.os.Build.VERSION.SDK_INT;
    org.robolectric.util.ReflectionHelpers.setStaticField(
        android.os.Build.VERSION.class, "SDK_INT", 37);
    try {
      Application app = RuntimeEnvironment.getApplication();
      app.getApplicationInfo().targetSdkVersion = 37;
      ShadowApplication shadowApp = Shadows.shadowOf(app);

      // 1. ACCESS_LOCAL_NETWORK enforcement on API 37.
      DatagramPacket lan =
          new DatagramPacket(new byte[1], 1, InetAddress.getByName("192.168.1.42"), 8080);
      SocketException e =
          assertThrows(SocketException.class, () -> AppSockets.checkLocalNetworkPermission(lan));
      assertTrue(e.getMessage().contains("EPERM"));

      // Loopback and DNS port 53 are allowed without permission.
      AppSockets.checkLocalNetworkPermission(
          new DatagramPacket(new byte[1], 1, InetAddress.getByName("127.0.0.1"), 8080));
      AppSockets.checkLocalNetworkPermission(
          new DatagramPacket(new byte[1], 1, InetAddress.getByName("192.168.1.1"), 53));

      // Granting ACCESS_LOCAL_NETWORK allows LAN traffic.
      shadowApp.grantPermissions("android.permission.ACCESS_LOCAL_NETWORK");
      AppSockets.checkLocalNetworkPermission(lan);

      // 2. SMS OTP 3-hour visibility delay in SmsProvider on API 37.
      SmsProvider.install(app);
      long t0 = 1_700_000_000_000L;
      SimulatorClock.setOverride(t0);

      ContentValues otp = new ContentValues();
      otp.put(Telephony.Sms.ADDRESS, "+15550199");
      otp.put(Telephony.Sms.BODY, "Your verification code is 654321.");
      otp.put(Telephony.Sms.DATE, t0);
      app.getContentResolver().insert(Telephony.Sms.Inbox.CONTENT_URI, otp);

      ContentValues regular = new ContentValues();
      regular.put(Telephony.Sms.ADDRESS, "+15550100");
      regular.put(Telephony.Sms.BODY, "Dinner at 7?");
      regular.put(Telephony.Sms.DATE, t0);
      app.getContentResolver().insert(Telephony.Sms.Inbox.CONTENT_URI, regular);

      // Immediately: only the regular SMS is visible; OTP is hidden.
      try (Cursor c =
          app.getContentResolver()
              .query(Telephony.Sms.Inbox.CONTENT_URI, new String[] {"body"}, null, null, null)) {
        assertEquals(1, c.getCount());
        assertTrue(c.moveToFirst());
        assertEquals("Dinner at 7?", c.getString(0));
      }

      // After 3 hours: both SMS messages are visible.
      SimulatorClock.setOverride(t0 + SmsMessages.OTP_DELAY_MS + 1000L);
      try (Cursor c =
          app.getContentResolver()
              .query(Telephony.Sms.Inbox.CONTENT_URI, new String[] {"body"}, null, null, null)) {
        assertEquals(2, c.getCount());
      }
      ShadowLooper.idleMainLooper();

      // 3. Policy matrix checks across API 33-37.
      assertFalse(BackOptIn.effectiveAppOptIn(null, 35, 35));
      assertTrue(BackOptIn.effectiveAppOptIn(Boolean.TRUE, 33, 33));
      assertFalse(BackOptIn.effectiveAppOptIn(Boolean.FALSE, 36, 36));
      assertTrue(BackOptIn.effectiveAppOptIn(null, 36, 36));
      assertFalse(BackOptIn.effectiveAppOptIn(null, 36, 35));
      assertTrue(BackOptIn.effectiveAppOptIn(null, 37, 37));

      assertTrue(Alarms.defaultExactAllowed(true, false, 33, 33));
      assertFalse(Alarms.defaultExactAllowed(true, false, 34, 33));
      assertTrue(Alarms.defaultExactAllowed(true, false, 34, 32));
      assertTrue(Alarms.defaultExactAllowed(false, true, 34, 34));

      assertEquals(1000, DeviceBroadcasts.effectivePriority(1000, 35));
      assertEquals(999, DeviceBroadcasts.effectivePriority(1000, 36));
      assertEquals(-999, DeviceBroadcasts.effectivePriority(-1000, 36));

      String webOtp = "Your login code is 123456.\n@example.com #123456";
      String retriever = "<#> Your Example code is: 987654\nFA+9qCX9VSu";
      String standardOtp = "Your verification code is 482910.";
      String normal = "Hey, want to grab lunch at 1230?";
      assertTrue(SmsMessages.isOtpDelayedForApp(webOtp, 37, 34, false));
      assertTrue(SmsMessages.isOtpDelayedForApp(retriever, 37, 34, false));
      assertFalse(SmsMessages.isOtpDelayedForApp(standardOtp, 37, 36, false));
      assertTrue(SmsMessages.isOtpDelayedForApp(standardOtp, 37, 37, false));
      assertFalse(SmsMessages.isOtpDelayedForApp(webOtp, 37, 37, true));
      assertFalse(SmsMessages.isOtpDelayedForApp(normal, 37, 37, false));
    } finally {
      org.robolectric.util.ReflectionHelpers.setStaticField(
          android.os.Build.VERSION.class, "SDK_INT", originalSdk);
    }
  }
}
