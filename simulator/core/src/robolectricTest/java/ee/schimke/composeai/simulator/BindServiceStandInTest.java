package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowContextImpl;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/**
 * An app's bind of its own service from a background thread is answered by a stand-in binder
 * (the service is created on the main thread); the connection must still get the service's own
 * binder, which in-process clients cast to their class. androidx.wear's complication update
 * requester binds its data source this way and failed with a {@code ClassCastException}.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowContextImpl.class})
public class BindServiceStandInTest {

  /** A service whose clients cast its binder to {@link LocalBinder}. */
  public static final class LocalService extends Service {
    final LocalBinder binder = new LocalBinder(this);

    @Override
    public IBinder onBind(Intent intent) {
      return binder;
    }
  }

  /** The binder an in-process client casts to. */
  public static final class LocalBinder extends Binder {
    final LocalService service;

    LocalBinder(LocalService service) {
      this.service = service;
    }
  }

  /**
   * Expo Go's Firebase Sessions binds in {@code Application.onCreate}, and the connection was
   * delivered before the session's navigator existed, with a null binder. It now waits for the
   * navigator and gets the service's own.
   */
  @Test
  public void aBindBeforeTheSessionConnectsOnceItStarts() throws Exception {
    Application app = registerLocalService();
    ReflectionHelpers.setStaticField(Navigator.class, "current", null);

    AtomicReference<IBinder> connected = new AtomicReference<>();
    ServiceConnection connection =
        new ServiceConnection() {
          @Override
          public void onServiceConnected(ComponentName name, IBinder service) {
            connected.set(service);
          }

          @Override
          public void onServiceDisconnected(ComponentName name) {}
        };
    Intent intent = new Intent().setComponent(new ComponentName(app, LocalService.class));
    assertTrue(app.bindService(intent, connection, Context.BIND_AUTO_CREATE));
    shadowOf(Looper.getMainLooper()).idle();
    assertNull("connected before the session started", connected.get());

    new Navigator(app, Protocol.create());
    shadowOf(Looper.getMainLooper()).idle();

    IBinder binder = connected.get();
    assertNotNull("onServiceConnected was not called", binder);
    assertTrue("got " + binder.getClass().getName(), binder instanceof LocalBinder);
  }

  private static Application registerLocalService() {
    Application app = RuntimeEnvironment.getApplication();
    ServiceInfo info = new ServiceInfo();
    info.packageName = app.getPackageName();
    info.name = LocalService.class.getName();
    info.exported = false;
    info.applicationInfo = app.getApplicationInfo();
    shadowOf(app.getPackageManager()).addOrUpdateService(info);
    Navigator.registerBindableServices(app);
    return app;
  }

  @Test
  public void backgroundBindConnectsWithTheServicesOwnBinder() throws Exception {
    Application app = registerLocalService();
    new Navigator(app, Protocol.create());

    AtomicReference<IBinder> connected = new AtomicReference<>();
    ServiceConnection connection =
        new ServiceConnection() {
          @Override
          public void onServiceConnected(ComponentName name, IBinder service) {
            connected.set(service);
          }

          @Override
          public void onServiceDisconnected(ComponentName name) {}
        };
    Intent intent = new Intent().setComponent(new ComponentName(app, LocalService.class));
    AtomicReference<Boolean> bound = new AtomicReference<>();
    Thread worker =
        new Thread(() -> bound.set(app.bindService(intent, connection, Context.BIND_AUTO_CREATE)));
    worker.start();
    worker.join();
    assertTrue(bound.get());

    shadowOf(Looper.getMainLooper()).idle();

    IBinder binder = connected.get();
    assertNotNull("onServiceConnected was not called", binder);
    assertTrue("got " + binder.getClass().getName(), binder instanceof LocalBinder);
    assertSame(LocalService.class, ((LocalBinder) binder).service.getClass());
  }
}
