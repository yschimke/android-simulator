package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * The watch system UI's side of an app asking for its tiles and Wear Widgets to be updated: {@code
 * TileService.getUpdater().requestUpdate} and Glance Wear's {@code GlanceWearWidget.triggerUpdate}
 * and {@code triggerUpdateAll}. An app reaches it through one of two services:
 *
 * <ul>
 *   <li>{@code androidx.wear.tiles.action.BIND_UPDATE_REQUESTER}, named with the provider's
 *       component and, optionally, one instance of it, has the provider asked again;
 *   <li>{@code androidx.glance.wear.action.BIND_UPDATE_REQUESTER}, is handed one widget's
 *       new document (what Glance Wear uses from API 37).
 * </ul>
 *
 * <p>The {@code androidx.wear.tiles.action.REQUEST_TILE_UPDATE} broadcast both libraries also send
 * from a debuggable app is for a separate viewer app, not for the watch.
 *
 * <p>Each update is taken at once. Wear OS 7's emulator image asks a widget at most once in 20
 * seconds, merging the updates in between, and waits for the screen to come on; pushed documents
 * it shows as they come.
 *
 * <p>The binders speak the AIDL's wire, so they do not depend on the app's own classes.
 */
public final class TileUpdates {

  static final String PULL_ACTION = "androidx.wear.tiles.action.BIND_UPDATE_REQUESTER";
  static final String PUSH_ACTION = "androidx.glance.wear.action.BIND_UPDATE_REQUESTER";

  /** The package androidx binds when no home activity or setting names the watch's system UI. */
  static final String SYSUI_PACKAGE = "com.google.android.wearable.app";

  private static final String PULL_DESCRIPTOR = "androidx.wear.tiles.TileUpdateRequesterService";
  private static final String PUSH_DESCRIPTOR =
      "androidx.glance.wear.parcel.IWearWidgetUpdateRequester";
  private static final String CALLBACK_DESCRIPTOR =
      "androidx.glance.wear.parcel.IExecutionCallback";

  private static final int GET_API_VERSION = IBinder.FIRST_CALL_TRANSACTION;
  private static final int REQUEST_UPDATE = IBinder.FIRST_CALL_TRANSACTION + 1;
  private static final int GET_INTERFACE_VERSION = IBinder.LAST_CALL_TRANSACTION;
  private static final int CALLBACK_ON_SUCCESS = IBinder.FIRST_CALL_TRANSACTION;
  private static final int CALLBACK_ON_ERROR = IBinder.FIRST_CALL_TRANSACTION + 1;

  /** {@code IWearWidgetUpdateRequester.UPDATE_ERROR_CODE_INVALID_REQUEST_ERROR}. */
  private static final int INVALID_REQUEST = 2;

  /** The {@code tile_id} of a request for every instance of the component. */
  static final int EVERY_INSTANCE = -1;

  /** One tile or widget in the carousel, for the Wear SDK's {@code TilesManager}. */
  public static final class Active {
    public final ComponentName component;
    public final int instanceId;
    /** {@code TilesManager.WIDGET_CONTAINER_TYPE_*}. */
    public final int containerType;

    Active(ComponentName component, int instanceId, int containerType) {
      this.component = component;
      this.instanceId = instanceId;
      this.containerType = containerType;
    }
  }

  private TileUpdates() {}

  static void install(Application app) {
    SimulatorHooks.setBindIntentCanonicalizer(TileUpdates::canonicalBindIntent);
    register(app, PULL_ACTION, new PullBinder(TileUpdates::host));
    register(app, PUSH_ACTION, new PushBinder(TileUpdates::push));
  }

  private static void register(Application app, String action, IBinder binder) {
    Intent intent = bindIntent(action);
    ComponentName component = intent.getComponent();
    ShadowApplication shadowApp = Shadows.shadowOf(app);
    shadowApp.setComponentNameAndServiceForBindServiceForIntent(intent, component, binder);
    Navigator.registerForeignBind(intent);
    // androidx looks the service up by its action before it binds it.
    PackageManager pm = app.getPackageManager();
    ShadowPackageManager packages = Shadows.shadowOf(pm);
    ServiceInfo service = new ServiceInfo();
    service.packageName = component.getPackageName();
    service.name = component.getClassName();
    service.exported = true;
    ResolveInfo resolved = new ResolveInfo();
    resolved.serviceInfo = service;
    packages.addResolveInfoForIntent(new Intent(action).setPackage(SYSUI_PACKAGE), resolved);
  }

  private static Intent bindIntent(String action) {
    String name = action.equals(PUSH_ACTION) ? "WidgetUpdateRequester" : "TileUpdateRequester";
    return new Intent(action)
        .setComponent(new ComponentName(SYSUI_PACKAGE, SYSUI_PACKAGE + "." + name));
  }

  /** A bind of either requester, as Robolectric was told of it: androidx also sets the package. */
  static Intent canonicalBindIntent(Intent intent) {
    String action = intent.getAction();
    return PULL_ACTION.equals(action) || PUSH_ACTION.equals(action) ? bindIntent(action) : intent;
  }

  /** Shows the document an app pushed for the widget with [id]: false when there is none. */
  interface Pushed {
    boolean show(int id, byte[] content, Bundle extras);
  }

  private static boolean push(int id, byte[] content, Bundle extras) {
    TileHost tiles = host();
    return tiles != null && tiles.pushUpdate(id, content, extras);
  }

  private static TileHost host() {
    WearSystemUi ui = WearSystemUi.current;
    return ui == null ? null : ui.tiles();
  }

  /** What the carousel holds, as {@code TilesManager.getActiveTiles} lists it. */
  public static List<Active> active() {
    TileHost host = host();
    return host == null ? Collections.emptyList() : host.active();
  }

  private static void requestUpdate(Supplier<TileHost> host, ComponentName component, int id) {
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              TileHost tiles = host.get();
              if (tiles != null) tiles.requestUpdate(component, id);
            });
  }

  /** {@code TileUpdateRequesterService}: the provider is asked for its tile or document again. */
  static final class PullBinder extends Binder {
    private final Supplier<TileHost> host;

    PullBinder(Supplier<TileHost> host) {
      this.host = host;
      attachInterface(null, PULL_DESCRIPTOR);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      switch (code) {
        case GET_API_VERSION:
          data.enforceInterface(PULL_DESCRIPTOR);
          reply.writeNoException();
          reply.writeInt(1);
          return true;
        case REQUEST_UPDATE:
          {
            data.enforceInterface(PULL_DESCRIPTOR);
            ComponentName component =
                data.readInt() == 0 ? null : ComponentName.CREATOR.createFromParcel(data);
            int id = EVERY_INSTANCE;
            if (data.readInt() != 0) {
              data.readInt(); // The payload's version.
              id = tileId(data.createByteArray());
            }
            if (component != null) requestUpdate(host, component, id);
            return true;
          }
        default:
          return super.onTransact(code, data, reply, flags);
      }
    }
  }

  /** {@code IWearWidgetUpdateRequester}: the widget's new document replaces the one it shows. */
  static final class PushBinder extends Binder {
    private final Pushed pushed;

    PushBinder(Pushed pushed) {
      this.pushed = pushed;
      attachInterface(null, PUSH_DESCRIPTOR);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      switch (code) {
        case GET_API_VERSION:
        case GET_INTERFACE_VERSION:
          data.enforceInterface(PUSH_DESCRIPTOR);
          reply.writeNoException();
          reply.writeInt(1);
          return true;
        case REQUEST_UPDATE:
          {
            data.enforceInterface(PUSH_DESCRIPTOR);
            int id = tileId(payload(data));
            Bundle[] extras = new Bundle[1];
            byte[] content = payload(data, extras);
            IBinder callback = data.readStrongBinder();
            new Handler(Looper.getMainLooper())
                .post(() -> answer(callback, id, pushed.show(id, content, extras[0])));
            return true;
          }
        default:
          return super.onTransact(code, data, reply, flags);
      }
    }

    /** The {@code payload} of a nullable AIDL parcelable, whose size comes first. */
    private static byte[] payload(Parcel data) {
      return payload(data, null);
    }

    /** As {@link #payload(Parcel)}, with the {@code Bundle} written after it put in [extras]. */
    private static byte[] payload(Parcel data, Bundle[] extras) {
      if (data.readInt() == 0) return null;
      int start = data.dataPosition();
      int size = data.readInt();
      byte[] payload = data.createByteArray();
      if (extras != null && data.dataPosition() < start + size) {
        extras[0] = data.readTypedObject(Bundle.CREATOR);
      }
      data.setDataPosition(start + size);
      return payload;
    }

    private static void answer(IBinder callback, int id, boolean shown) {
      if (callback == null) return;
      Parcel data = Parcel.obtain();
      try {
        data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
        if (!shown) {
          data.writeInt(INVALID_REQUEST);
          data.writeString("no widget with id " + id + " is in the carousel");
        }
        callback.transact(
            shown ? CALLBACK_ON_SUCCESS : CALLBACK_ON_ERROR, data, null, IBinder.FLAG_ONEWAY);
      } catch (RemoteException e) {
        // The app went away with its request.
      } finally {
        data.recycle();
      }
    }
  }

  /**
   * Field 1, a varint, of {@code TileUpdateRequest} ({@code tile_id}) or {@code
   * WearWidgetUpdateRequestProto} ({@code id}); {@link #EVERY_INSTANCE} when it is not set.
   */
  static int tileId(byte[] proto) {
    if (proto == null || proto.length < 2 || proto[0] != 0x08) return EVERY_INSTANCE;
    long value = 0;
    for (int i = 1, shift = 0; i < proto.length && shift < 64; i++, shift += 7) {
      value |= (long) (proto[i] & 0x7f) << shift;
      if (proto[i] >= 0) return (int) value;
    }
    return EVERY_INSTANCE;
  }
}
