package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/**
 * {@link GlassesCore}'s Projected services over the wire Jetpack XR's {@code
 * androidx.xr.projected.platform} AIDL proxies speak, and found as Jetpack XR finds them.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class GlassesCoreWireTest {

  private static final String PLATFORM = "androidx.xr.projected.platform.";

  private Application app;
  private GlassesCore core;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    core = GlassesCore.install(app);
  }

  @Test
  public void theProjectedServiceIsTheOneSystemServiceForItsAction() {
    List<ResolveInfo> found =
        app.getPackageManager()
            .queryIntentServices(
                new Intent(GlassesCore.ACTION_BIND), PackageManager.MATCH_SYSTEM_ONLY);
    assertEquals(1, found.size());
    assertEquals(GlassesCore.PACKAGE, found.get(0).serviceInfo.packageName);
    ResolveInfo engagement =
        app.getPackageManager()
            .resolveService(
                new Intent(GlassesCore.ACTION_ENGAGEMENT_BIND), PackageManager.MATCH_ALL);
    assertNotNull(engagement);
    assertEquals(GlassesCore.ENGAGEMENT_SERVICE.getClassName(), engagement.serviceInfo.name);
  }

  @Test
  public void aBindByComponentAndActionGetsTheBinder() {
    IBinder[] bound = new IBinder[1];
    ServiceConnection connection =
        new ServiceConnection() {
          @Override
          public void onServiceConnected(ComponentName name, IBinder service) {
            bound[0] = service;
          }

          @Override
          public void onServiceDisconnected(ComponentName name) {}
        };
    Intent intent =
        new Intent(GlassesCore.ACTION_BIND).setComponent(GlassesCore.PROJECTED_SERVICE);
    assertTrue(app.bindService(intent, connection, Context.BIND_AUTO_CREATE));
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertSame(core.projectedService(), bound[0]);
  }

  @Test
  public void reportsVersionOneAndADisplayCapableDevice() throws Exception {
    Parcel reply = call(GlassesCore.TRANSACTION_GET_INTERFACE_VERSION, data -> {});
    assertEquals(GlassesCore.VERSION, reply.readInt());
    reply.recycle();
    reply = call(GlassesCore.IS_DISPLAY_CAPABLE, data -> {});
    assertEquals(1, reply.readInt());
    reply.recycle();
    reply = call(GlassesCore.GET_AUDIO_DEVICE_IDS, data -> {});
    assertEquals(0, reply.createIntArray().length);
    reply.recycle();
  }

  @Test
  public void batteryListenersHearTheStateNowAndOnEachChange() throws Exception {
    Listener listener =
        new Listener(
            PLATFORM + "IBatteryStateListener",
            data -> {
              assertEquals(1, data.readInt());
              data.readInt(); // the parcelable's size
              return (data.readInt() != 0 ? "charging " : "") + data.readInt();
            });
    call(GlassesCore.REGISTER_BATTERY_LISTENER, data -> data.writeStrongBinder(listener)).recycle();
    core.command(new JSONObject().put("batteryLevel", 12).put("charging", true));
    assertEquals(List.of("80", "charging 12"), listener.calls);
    call(GlassesCore.UNREGISTER_BATTERY_LISTENER, data -> data.writeStrongBinder(listener))
        .recycle();
    core.command(new JSONObject().put("batteryLevel", 50));
    assertEquals(2, listener.calls.size());
  }

  @Test
  public void deviceStateListenersHearActiveAndInactive() throws Exception {
    Listener listener =
        new Listener(
            PLATFORM + "IProjectedDeviceStateListener",
            data -> {
              int state = data.readInt();
              assertEquals(1, data.readInt());
              Bundle.CREATOR.createFromParcel(data);
              return String.valueOf(state);
            });
    call(GlassesCore.REGISTER_STATE_LISTENER, data -> data.writeStrongBinder(listener)).recycle();
    core.command(new JSONObject().put("active", false));
    assertEquals(List.of("1", "0"), listener.calls);
  }

  @Test
  public void theCameraButtonReachesInputListeners() throws Exception {
    Listener listener =
        new Listener(
            PLATFORM + "IProjectedInputEventListener",
            data -> {
              assertEquals(1, data.readInt());
              data.readInt();
              return "action " + data.readInt();
            });
    call(GlassesCore.REGISTER_INPUT_LISTENER, data -> data.writeStrongBinder(listener)).recycle();
    core.command(new JSONObject().put("action", "camera"));
    assertEquals(List.of("action " + GlassesCore.INPUT_TOGGLE_APP_CAMERA), listener.calls);
    assertTrue(core.inUse());
  }

  @Test
  public void aPermissionRequestIsAllowedWithAnIntentForTheGlasses() throws Exception {
    Listener callback =
        new Listener(
            PLATFORM + "IProjectedPermissionRequestCallback",
            data -> {
              int state = data.readInt();
              assertEquals(1, data.readInt());
              PendingIntent intent = PendingIntent.CREATOR.createFromParcel(data);
              return state + " " + (intent != null);
            });
    call(
            GlassesCore.LAUNCH_PERMISSION_REQUEST,
            data -> {
              data.writeInt(1);
              int start = data.dataPosition();
              data.writeInt(0);
              data.writeStringArray(new String[] {"android.permission.CAMERA"});
              int end = data.dataPosition();
              data.setDataPosition(start);
              data.writeInt(end - start);
              data.setDataPosition(end);
              data.writeStrongBinder(callback);
            })
        .recycle();
    assertEquals(List.of(GlassesCore.PERMISSION_ALLOWED + " true"), callback.calls);
    assertEquals(1, core.describe().getInt("permissionRequests"));
  }

  @Test
  public void engagementCallbacksHearTheFlagsOneWay() throws Exception {
    Listener callback =
        new Listener(PLATFORM + "IEngagementModeCallback", data -> String.valueOf(data.readInt()));
    Parcel data = Parcel.obtain();
    data.writeInterfaceToken(GlassesCore.ENGAGEMENT);
    data.writeStrongBinder(callback);
    core.engagementService()
        .transact(GlassesCore.REGISTER_ENGAGEMENT_CALLBACK, data, null, IBinder.FLAG_ONEWAY);
    data.recycle();
    core.command(new JSONObject().put("visualsOn", false));
    assertEquals(List.of("3", "2"), callback.calls);
    assertEquals(IBinder.FLAG_ONEWAY, callback.lastFlags);
  }

  private interface Writer {
    void write(Parcel data);
  }

  /** Calls {@code IProjectedService} as its proxy does, and returns the reply past its status. */
  private Parcel call(int code, Writer writer) throws Exception {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(GlassesCore.SERVICE);
      writer.write(data);
      assertTrue(core.projectedService().transact(code, data, reply, 0));
      reply.setDataPosition(0);
      reply.readException();
      return reply;
    } finally {
      data.recycle();
    }
  }

  /** An app's AIDL listener: each call to its one method, read by [reader]. */
  private static final class Listener extends Binder {
    final String descriptor;
    final Function<Parcel, String> reader;
    final List<String> calls = new ArrayList<>();
    int lastFlags;

    Listener(String descriptor, Function<Parcel, String> reader) {
      this.descriptor = descriptor;
      this.reader = reader;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
      assertEquals(FIRST_CALL_TRANSACTION, code);
      data.enforceInterface(descriptor);
      calls.add(reader.apply(data));
      lastFlags = flags;
      if (reply != null) reply.writeNoException();
      return true;
    }
  }
}
