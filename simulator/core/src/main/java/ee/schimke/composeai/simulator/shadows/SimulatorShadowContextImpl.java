package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.DeviceBroadcasts;
import ee.schimke.composeai.simulator.DeviceProviders;
import ee.schimke.composeai.simulator.DeviceServices;
import ee.schimke.composeai.simulator.Navigator;
import ee.schimke.composeai.simulator.SimulatorHooks;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.StrictMode;
import android.os.UserHandle;
import java.io.File;
import java.util.concurrent.Executor;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowContextImpl;

/**
 * Robolectric's {@code ContextImpl} shadow, telling {@link Navigator} about each {@code
 * bindService} before Robolectric looks the intent up. Robolectric answers a bind with the binder
 * registered for that exact intent, action and extras' filter included; an app's own explicit bind
 * resolves by component on a device, and Firebase Sessions binds with an action of {@code "0"}.
 * Also routes the app's explicit broadcasts to its manifest receivers ({@link
 * Navigator#appSentBroadcast}), starts the deadline a {@code startForegroundService} sets ({@link
 * Navigator#expectForeground}), and ensures {@code shared_prefs/} exists before {@code
 * getSharedPreferences} trips {@code StrictMode} {@code DiskWriteViolation} on {@code Os.mkdir}.
 * Added to the shadow map by {@link SimulatorSandbox}.
 */
@Implements(className = "android.app.ContextImpl", isInAndroidSdk = false)
public class SimulatorShadowContextImpl extends ShadowContextImpl {

  @RealObject private Context realContextImpl;

  /**
   * Ensures {@code <dataDir>/shared_prefs} exists before {@code ContextImpl.getPreferencesDir()}
   * creates it via {@code Os.mkdir}. AndroidX libraries such as {@code
   * androidx.wear.tiles.DiskAccessAllowedPrefs.wrap} only relax disk reads (not disk writes)
   * around {@code getSharedPreferences}, assuming the directory already exists; on a fresh
   * simulator data dir that first {@code Os.mkdir} otherwise triggers {@code StrictMode} {@code
   * DiskWriteViolation} on apps with {@code penaltyDeath()}. Restoring the caller's policy before
   * calling {@code super} preserves real {@code DiskReadViolation} checks.
   */
  @Implementation
  @Override
  protected SharedPreferences getSharedPreferences(String name, int mode) {
    ensureSharedPrefsDir();
    return super.getSharedPreferences(name, mode);
  }

  private void ensureSharedPrefsDir() {
    if (realContextImpl == null) return;
    StrictMode.ThreadPolicy previous = StrictMode.allowThreadDiskWrites();
    try {
      File dataDir = realContextImpl.getDataDir();
      if (dataDir != null) {
        File prefsDir = new File(dataDir, "shared_prefs");
        if (!prefsDir.isDirectory()) prefsDir.mkdirs();
      }
    } finally {
      StrictMode.setThreadPolicy(previous);
    }
  }

  // Robolectric 4.19 shadows the one method every bind goes through, in its three shapes.
  @Implementation(maxSdk = Build.VERSION_CODES.P)
  @Override
  protected boolean bindServiceCommon(
      Intent service,
      ServiceConnection connection,
      int flags,
      android.os.Handler handler,
      UserHandle user) {
    return bindNoted(
        service,
        connection,
        flags,
        null,
        (s, c) -> super.bindServiceCommon(s, c, flags, handler, user));
  }

  @Implementation(minSdk = Build.VERSION_CODES.Q, maxSdk = Build.VERSION_CODES.TIRAMISU)
  @Override
  protected boolean bindServiceCommon(
      Intent service,
      ServiceConnection connection,
      int flags,
      String instanceName,
      android.os.Handler handler,
      Executor executor,
      UserHandle user) {
    return bindNoted(
        service,
        connection,
        flags,
        executor,
        (s, c) -> super.bindServiceCommon(s, c, flags, instanceName, handler, executor, user));
  }

  @Implementation(minSdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
  @Override
  protected boolean bindServiceCommon(
      Intent service,
      ServiceConnection connection,
      long flags,
      String instanceName,
      android.os.Handler handler,
      Executor executor,
      UserHandle user) {
    return bindNoted(
        service,
        connection,
        (int) flags,
        executor,
        (s, c) -> super.bindServiceCommon(s, c, flags, instanceName, handler, executor, user));
  }

  private interface Bind {
    boolean bind(Intent service, ServiceConnection connection);
  }

  private boolean bindNoted(
      Intent service, ServiceConnection connection, int flags, Executor executor, Bind bind) {
    // Another of the device's apps' service is bound in that app (DeviceServices).
    if (DeviceServices.ownerOf(service) != null) {
      return DeviceServices.bind(service, connection, flags, executor);
    }
    service = SimulatorHooks.canonicalBindIntent(service);
    boolean standIn = Navigator.prepareBind(service);
    Navigator.recordBind(service);
    boolean bound = false;
    try {
      bound = bind.bind(service, deferred(connection, standIn));
      return bound;
    } finally {
      if (!bound) Navigator.consumeBound(service);
    }
  }

  @Implementation
  @Override
  protected void unbindService(ServiceConnection connection) {
    if (DeviceServices.unbind(connection)) return;
    ServiceConnection wrapper;
    synchronized (DEFERRED) {
      wrapper = DEFERRED.remove(connection);
    }
    super.unbindService(wrapper != null ? wrapper : connection);
  }

  /** Another of the device's apps' service is started in that app ({@link DeviceServices}). */
  @Implementation
  @Override
  protected android.content.ComponentName startService(Intent service) {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordIntent("service", service);
    android.content.ComponentName intercepted = SimulatorHooks.interceptStartService(service);
    if (intercepted != null) return intercepted;
    if (DeviceServices.ownerOf(service) != null) return DeviceServices.start(service, false);
    return super.startService(service);
  }

  @Implementation
  @Override
  protected boolean stopService(Intent service) {
    if (DeviceServices.ownerOf(service) != null) return DeviceServices.stop(service);
    return super.stopService(service);
  }

  /**
   * Android 14 (API 34+): dynamic receivers registered by apps targeting API 34+ must specify
   * {@code RECEIVER_EXPORTED} or {@code RECEIVER_NOT_EXPORTED} unless the receiver is null (sticky
   * lookup) or the filter listens exclusively to protected system broadcasts. Specifying both flags
   * is always an {@link IllegalArgumentException} on API 33+.
   */
  @Implementation
  @Override
  protected android.content.Intent registerReceiver(
      android.content.BroadcastReceiver receiver, android.content.IntentFilter filter) {
    validateReceiverFlags(receiver, filter, 0);
    return super.registerReceiver(receiver, filter);
  }

  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected android.content.Intent registerReceiver(
      android.content.BroadcastReceiver receiver, android.content.IntentFilter filter, int flags) {
    validateReceiverFlags(receiver, filter, flags);
    return super.registerReceiver(receiver, filter, flags);
  }

  @Implementation
  @Override
  protected android.content.Intent registerReceiver(
      android.content.BroadcastReceiver receiver,
      android.content.IntentFilter filter,
      String broadcastPermission,
      android.os.Handler scheduler) {
    validateReceiverFlags(receiver, filter, 0);
    return super.registerReceiver(receiver, filter, broadcastPermission, scheduler);
  }

  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected android.content.Intent registerReceiver(
      android.content.BroadcastReceiver receiver,
      android.content.IntentFilter filter,
      String broadcastPermission,
      android.os.Handler scheduler,
      int flags) {
    validateReceiverFlags(receiver, filter, flags);
    return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags);
  }

  static void validateReceiverFlags(
      android.content.BroadcastReceiver receiver, android.content.IntentFilter filter, int flags) {
    if (Build.VERSION.SDK_INT < 33) return;
    boolean exported = (flags & Context.RECEIVER_EXPORTED) != 0;
    boolean notExported = (flags & Context.RECEIVER_NOT_EXPORTED) != 0;
    if (exported && notExported) {
      throw new IllegalArgumentException(
          "Cannot specify both RECEIVER_EXPORTED and RECEIVER_NOT_EXPORTED");
    }
    if (Build.VERSION.SDK_INT < 34 || receiver == null || exported || notExported) return;
    android.app.Application app = RuntimeEnvironment.getApplication();
    if (app == null || ee.schimke.composeai.simulator.Permissions.targetSdk(app) < 34) return;
    if (isOnlySystemBroadcasts(filter)) return;
    throw new SecurityException(
        app.getPackageName()
            + ": One of RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED should be specified when a"
            + " receiver isn't being registered exclusively for system broadcasts");
  }

  /** Whether [filter] has at least one action and every action is a protected system broadcast. */
  static boolean isOnlySystemBroadcasts(android.content.IntentFilter filter) {
    if (filter == null) return false;
    int count = filter.countActions();
    if (count == 0) return false;
    for (int i = 0; i < count; i++) {
      String action = filter.getAction(i);
      if (action == null
          || !(action.startsWith("android.") || action.startsWith("com.android.internal."))) {
        return false;
      }
    }
    return true;
  }

  /**
   * The app's explicit broadcast also reaches its manifest receivers, which Robolectric does not
   * register for an APK: see {@link Navigator#appSentBroadcast}.
   */
  @Implementation
  @Override
  protected void sendBroadcast(Intent intent) {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordIntent("broadcast", intent);
    if (SimulatorHooks.interceptBroadcast(intent)) return;
    // The device's other apps get it too; one naming another app is that app's alone.
    if (DeviceBroadcasts.send(intent, null)) return;
    if (!Navigator.appSentBroadcast(intent)) super.sendBroadcast(intent);
  }

  @Implementation
  @Override
  protected void sendBroadcast(Intent intent, String receiverPermission) {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordIntent("broadcast", intent);
    if (SimulatorHooks.interceptBroadcast(intent)) return;
    if (DeviceBroadcasts.send(intent, receiverPermission)) return;
    // The receivers are the app's own, so they hold the permission when the app does; when it does
    // not, Robolectric's delivery applies the check and no manifest receiver could pass it.
    boolean held =
        receiverPermission == null
            || RuntimeEnvironment.getApplication().checkSelfPermission(receiverPermission)
                == PackageManager.PERMISSION_GRANTED;
    if (!held || !Navigator.appSentBroadcast(intent)) {
      super.sendBroadcast(intent, receiverPermission);
    }
  }

  /**
   * An ordered broadcast that a receiver in another of the device's apps also gets runs across them
   * all ({@link DeviceBroadcasts#sendOrdered}); otherwise Robolectric delivers it.
   */
  @Implementation
  @Override
  protected void sendOrderedBroadcast(Intent intent, String receiverPermission) {
    if (DeviceBroadcasts.sendOrdered(intent, receiverPermission, null, null, 0, null, null)) {
      return;
    }
    super.sendOrderedBroadcast(intent, receiverPermission);
  }

  @Implementation
  @Override
  protected void sendOrderedBroadcast(
      Intent intent,
      String receiverPermission,
      android.content.BroadcastReceiver resultReceiver,
      android.os.Handler scheduler,
      int initialCode,
      String initialData,
      android.os.Bundle initialExtras) {
    if (DeviceBroadcasts.sendOrdered(
        intent,
        receiverPermission,
        resultReceiver,
        scheduler,
        initialCode,
        initialData,
        initialExtras)) {
      return;
    }
    super.sendOrderedBroadcast(
        intent,
        receiverPermission,
        resultReceiver,
        scheduler,
        initialCode,
        initialData,
        initialExtras);
  }

  /** A sticky broadcast is kept by the device's other apps too ({@link DeviceBroadcasts}). */
  @Implementation
  @Override
  protected void sendStickyBroadcast(Intent intent) {
    DeviceBroadcasts.sendSticky(intent);
    super.sendStickyBroadcast(intent);
  }

  /**
   * A URI of one of this app's providers granted to another of the device's apps, which may then
   * open it ({@link DeviceProviders}).
   */
  @Implementation
  protected void grantUriPermission(String toPackage, android.net.Uri uri, int modeFlags) {
    DeviceProviders.grant(toPackage, uri, modeFlags);
  }

  @Implementation
  protected void revokeUriPermission(android.net.Uri uri, int modeFlags) {
    DeviceProviders.revoke(uri, modeFlags);
  }

  /**
   * The system services Robolectric has no fetcher for, which a device always has: {@code
   * AppFunctionManager} (API 36), whose calls {@link SimulatorShadowAppFunctionManager} answers.
   * And one {@code LocationManager} for every context, as a device has one location service:
   * Robolectric keeps providers and fixes per instance, and a {@code ContextImpl} caches its own,
   * so a fix the {@code location} command gives the application's would not reach a service's or a
   * car app's {@code CarContext}.
   */
  @Implementation
  @Override
  protected Object getSystemService(String name) {
    if (Context.LOCATION_SERVICE.equals(name)) return locationManager(name);
    Object service = super.getSystemService(name);
    if (service == null && "app_function".equals(name) && Build.VERSION.SDK_INT >= 36) {
      service = appFunctionManager();
    }
    return service;
  }

  private static Object location;
  private static Object locationApp;

  /** The launch's one {@code LocationManager}: the first context to ask creates it. */
  private Object locationManager(String name) {
    Object app = RuntimeEnvironment.getApplication();
    synchronized (SimulatorShadowContextImpl.class) {
      if (location == null || locationApp != app) {
        Object created = super.getSystemService(name);
        if (created == null) return null;
        location = created;
        locationApp = app;
      }
      return location;
    }
  }

  private static Object appFunctions;

  /** One {@code AppFunctionManager}, built through its hidden constructor with no binder. */
  private static synchronized Object appFunctionManager() {
    if (appFunctions != null) return appFunctions;
    try {
      Class<?> type = Class.forName("android.app.appfunctions.AppFunctionManager");
      java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructors()[0];
      Object[] args = new Object[constructor.getParameterCount()];
      Class<?>[] types = constructor.getParameterTypes();
      for (int i = 0; i < args.length; i++) {
        if (android.content.Context.class.isAssignableFrom(types[i])) {
          args[i] = RuntimeEnvironment.getApplication();
        }
      }
      constructor.setAccessible(true);
      appFunctions = constructor.newInstance(args);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("app functions: no AppFunctionManager: " + e);
    }
    return appFunctions;
  }

  /** Starts the system's clock on the service calling {@code startForeground}. */
  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected android.content.ComponentName startForegroundService(Intent service) {
    if (DeviceServices.ownerOf(service) != null) return DeviceServices.start(service, true);
    Navigator.expectForeground(service);
    return super.startForegroundService(service);
  }

  /** The wrappers of deferred binds' connections, by the app's own, for {@code unbindService}. */
  private static final java.util.Map<ServiceConnection, ServiceConnection> DEFERRED =
      new java.util.IdentityHashMap<>();

  /**
   * [connection], or, for a bind made while a service is in its {@code onCreate} ({@link
   * Navigator#bindDeferred}) or one answered by a stand-in binder ([standIn]: made off the main
   * thread, as androidx's complication update requester binds from a coroutine), a wrapper handing
   * it the service's own binder when Robolectric delivers the connection, by then created, as a
   * device delivers it after the creation. An in-process service's binder is often cast to its
   * own class ({@code LocalBinder}, {@code ComplicationDataRequester}), which the stand-in is not.
   */
  private static ServiceConnection deferred(ServiceConnection connection, boolean standIn) {
    if (connection == null || !(standIn || Navigator.bindDeferred())) return connection;
    ServiceConnection wrapper =
        new ServiceConnection() {
          @Override
          public void onServiceConnected(android.content.ComponentName name, IBinder binder) {
            Runnable connect =
                () -> {
                  // Unbound while it waited for the session (which unbinds every service bound
                  // with this connection): never connected.
                  synchronized (DEFERRED) {
                    if (!DEFERRED.containsKey(connection)) return;
                  }
                  connection.onServiceConnected(name, Navigator.materialize(binder));
                };
            if (!Navigator.connectOnceReady(binder, connect)) connect.run();
          }

          @Override
          public void onServiceDisconnected(android.content.ComponentName name) {
            connection.onServiceDisconnected(name);
          }

          @Override
          public void onBindingDied(android.content.ComponentName name) {
            connection.onBindingDied(name);
          }

          @Override
          public void onNullBinding(android.content.ComponentName name) {
            connection.onNullBinding(name);
          }
        };
    synchronized (DEFERRED) {
      DEFERRED.put(connection, wrapper);
    }
    return wrapper;
  }
}
