package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * The glasses' companion on the phone, Glasses Core ({@code com.google.android.glasses.core}), as
 * far as Jetpack XR's {@code androidx.xr.projected} reaches it: the system service behind {@code
 * androidx.xr.projected.ACTION_BIND} ({@code IProjectedService}) and the engagement-mode service
 * behind {@code androidx.xr.projected.ACTION_ENGAGEMENT_BIND} ({@code IEngagementModeService}).
 *
 * <p>Jetpack XR finds each with {@code queryIntentServices(…, MATCH_SYSTEM_ONLY)} (or {@code
 * resolveService} and a system-app check), so a stand-in system package declares them, and binds
 * them, so Robolectric answers the bind with this class's binders. They speak the stable-AIDL wire
 * format of {@code androidx.xr.projected.platform} (version 1) without its classes, which only the
 * app carries: {@code ProjectedDeviceController.create} connects, reports the glasses as display
 * capable, and its battery, device state, engagement and input listeners hear what the {@code
 * glasses} command and the Glasses control panel set.
 *
 * <p>The camera button ({@code TOGGLE_APP_CAMERA}) goes to the app's input event listeners, else to
 * the activity it set as the input receiver. A projected permission request is allowed, so the
 * app's host trampoline asks for the permissions on the phone, where the simulator's own permission
 * prompts answer it. The glasses have no audio devices here ({@code getAudioDeviceIds} is empty).
 */
public final class GlassesCore {

  public static final String PACKAGE = "com.google.android.glasses.core";
  static final String ACTION_BIND = "androidx.xr.projected.ACTION_BIND";
  static final String ACTION_ENGAGEMENT_BIND = "androidx.xr.projected.ACTION_ENGAGEMENT_BIND";
  static final ComponentName PROJECTED_SERVICE =
      new ComponentName(PACKAGE, PACKAGE + ".projected.ProjectedService");
  static final ComponentName ENGAGEMENT_SERVICE =
      new ComponentName(PACKAGE, PACKAGE + ".projected.EngagementModeService");
  /** Where a projected permission request sends the glasses while the phone asks. */
  static final ComponentName PERMISSION_PROMPT =
      new ComponentName(PACKAGE, PACKAGE + ".projected.PermissionPromptActivity");

  private static final String PLATFORM = "androidx.xr.projected.platform.";
  static final String SERVICE = PLATFORM + "IProjectedService";
  static final String ENGAGEMENT = PLATFORM + "IEngagementModeService";
  private static final String BATTERY_LISTENER = PLATFORM + "IBatteryStateListener";
  private static final String STATE_LISTENER = PLATFORM + "IProjectedDeviceStateListener";
  private static final String INPUT_LISTENER = PLATFORM + "IProjectedInputEventListener";
  private static final String PERMISSION_CALLBACK = PLATFORM + "IProjectedPermissionRequestCallback";
  private static final String ENGAGEMENT_CALLBACK = PLATFORM + "IEngagementModeCallback";

  /** The interface version these binders speak, and the stable-AIDL version transaction. */
  static final int VERSION = 1;

  static final int TRANSACTION_GET_INTERFACE_VERSION = 16777215;

  // IProjectedService, in declaration order.
  static final int REGISTER_INPUT_LISTENER = IBinder.FIRST_CALL_TRANSACTION;
  static final int UNREGISTER_INPUT_LISTENER = IBinder.FIRST_CALL_TRANSACTION + 1;
  static final int ADD_WINDOW_FLAGS = IBinder.FIRST_CALL_TRANSACTION + 2;
  static final int CLEAR_WINDOW_FLAGS = IBinder.FIRST_CALL_TRANSACTION + 3;
  static final int IS_DISPLAY_CAPABLE = IBinder.FIRST_CALL_TRANSACTION + 4;
  static final int REGISTER_STATE_LISTENER = IBinder.FIRST_CALL_TRANSACTION + 5;
  static final int UNREGISTER_STATE_LISTENER = IBinder.FIRST_CALL_TRANSACTION + 6;
  static final int GET_AUDIO_DEVICE_IDS = IBinder.FIRST_CALL_TRANSACTION + 7;
  static final int REGISTER_BATTERY_LISTENER = IBinder.FIRST_CALL_TRANSACTION + 8;
  static final int UNREGISTER_BATTERY_LISTENER = IBinder.FIRST_CALL_TRANSACTION + 9;
  static final int LAUNCH_PERMISSION_REQUEST = IBinder.FIRST_CALL_TRANSACTION + 10;
  static final int FINISH_PERMISSION_REQUEST = IBinder.FIRST_CALL_TRANSACTION + 11;
  static final int SET_INPUT_RECEIVER = IBinder.FIRST_CALL_TRANSACTION + 12;
  static final int CLEAR_INPUT_RECEIVER = IBinder.FIRST_CALL_TRANSACTION + 13;

  // IEngagementModeService (oneway).
  static final int REGISTER_ENGAGEMENT_CALLBACK = IBinder.FIRST_CALL_TRANSACTION;
  static final int UNREGISTER_ENGAGEMENT_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 1;

  /** {@code ProjectedDeviceState}. */
  static final int STATE_INACTIVE = 0;

  static final int STATE_ACTIVE = 1;
  /** {@code ProjectedPermissionRequestState.ALLOWED}. */
  static final int PERMISSION_ALLOWED = 0;
  /** {@code ProjectedInputAction.TOGGLE_APP_CAMERA}. */
  static final int INPUT_TOGGLE_APP_CAMERA = 0;

  static final int ENGAGEMENT_VISUALS_ON = 1;
  static final int ENGAGEMENT_AUDIO_ON = 1 << 1;

  private static volatile GlassesCore current;

  private final Application app;
  private final List<IBinder> batteryListeners = new CopyOnWriteArrayList<>();
  private final List<IBinder> stateListeners = new CopyOnWriteArrayList<>();
  private final List<IBinder> inputListeners = new CopyOnWriteArrayList<>();
  private final List<IBinder> engagementCallbacks = new CopyOnWriteArrayList<>();
  private final IBinder projectedService = new ProjectedServiceBinder();
  private final IBinder engagementService = new EngagementServiceBinder();

  private volatile int batteryLevel = 80;
  private volatile boolean charging;
  private volatile boolean active = true;
  private volatile boolean visualsOn = true;
  private volatile boolean audioOn = true;
  private volatile int windowFlags;
  private volatile PendingIntent inputReceiver;
  private volatile int permissionRequests;
  private volatile String lastInput = "";

  private GlassesCore(Application app) {
    this.app = app;
  }

  /** The glasses' companion of this simulator, or null before {@link #install}. */
  public static GlassesCore current() {
    return current;
  }

  /**
   * Declares Glasses Core's services as a system package's, unless one is installed (one of the
   * device's apps, the real thing), and answers their binds. Once per app; later calls return it.
   */
  public static synchronized GlassesCore install(Application app) {
    if (current != null && current.app == app) return current;
    GlassesCore core = new GlassesCore(app);
    ShadowPackageManager packages = Shadows.shadowOf(app.getPackageManager());
    if (!installed(app.getPackageManager())) {
      ApplicationInfo application = new ApplicationInfo();
      application.packageName = PACKAGE;
      application.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
      application.enabled = true;
      PackageInfo info = new PackageInfo();
      info.packageName = PACKAGE;
      info.applicationInfo = application;
      PackageSignatures.apply(info, ApkSigners.platform());
      packages.installPackage(info);
      service(packages, application, PROJECTED_SERVICE, ACTION_BIND);
      service(packages, application, ENGAGEMENT_SERVICE, ACTION_ENGAGEMENT_BIND);
    }
    ShadowApplication shadowApp = Shadows.shadowOf(app);
    shadowApp.setComponentNameAndServiceForBindServiceForIntent(
        bindIntent(PROJECTED_SERVICE, ACTION_BIND), PROJECTED_SERVICE, core.projectedService);
    shadowApp.setComponentNameAndServiceForBindServiceForIntent(
        bindIntent(ENGAGEMENT_SERVICE, ACTION_ENGAGEMENT_BIND),
        ENGAGEMENT_SERVICE,
        core.engagementService);
    Navigator.registerForeignBind(bindIntent(PROJECTED_SERVICE, ACTION_BIND));
    Navigator.registerForeignBind(bindIntent(ENGAGEMENT_SERVICE, ACTION_ENGAGEMENT_BIND));
    current = core;
    return core;
  }

  /**
   * The intent Robolectric matches a bind against: Jetpack XR binds {@code ACTION_BIND} by
   * component and action, and engagement mode by action and package; either reaches the one
   * registered service of its action.
   */
  public static Intent canonicalBindIntent(Intent intent) {
    ComponentName component = intent.getComponent();
    String pkg = component != null ? component.getPackageName() : intent.getPackage();
    if (!PACKAGE.equals(pkg)) return intent;
    if (ACTION_ENGAGEMENT_BIND.equals(intent.getAction())
        || ENGAGEMENT_SERVICE.equals(component)) {
      return bindIntent(ENGAGEMENT_SERVICE, ACTION_ENGAGEMENT_BIND);
    }
    return bindIntent(PROJECTED_SERVICE, ACTION_BIND);
  }

  static Intent bindIntent(ComponentName component, String action) {
    return new Intent(action).setComponent(component);
  }

  private static void service(
      ShadowPackageManager packages,
      ApplicationInfo application,
      ComponentName component,
      String action) {
    ServiceInfo service = packages.addServiceIfNotPresent(component);
    service.exported = true;
    service.applicationInfo = application;
    packages.addOrUpdateService(service);
    packages.addIntentFilterForService(component, new IntentFilter(action));
  }

  private static boolean installed(PackageManager manager) {
    try {
      manager.getPackageInfo(PACKAGE, 0);
      return true;
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  /** The {@code IProjectedService} binder, for wire-level tests. */
  public IBinder projectedService() {
    return projectedService;
  }

  /** The {@code IEngagementModeService} binder, for wire-level tests. */
  public IBinder engagementService() {
    return engagementService;
  }

  /** Whether the app is connected to Glasses Core: any listener or callback registered. */
  public boolean inUse() {
    return !batteryListeners.isEmpty()
        || !stateListeners.isEmpty()
        || !inputListeners.isEmpty()
        || !engagementCallbacks.isEmpty()
        || inputReceiver != null;
  }

  /** The state the {@code glasses} command reports and the Glasses panel shows. */
  public JSONObject describe() throws JSONException {
    return new JSONObject()
        .put("display", ProjectedGlasses.displayId())
        .put("deviceName", ProjectedGlasses.displayId() >= 0 ? ProjectedGlasses.DEVICE_NAME : "")
        .put("active", active)
        .put("batteryLevel", batteryLevel)
        .put("charging", charging)
        .put("visualsOn", visualsOn)
        .put("audioOn", audioOn)
        .put("windowFlags", windowFlags)
        .put("inputReceiver", inputReceiver != null)
        .put("permissionRequests", permissionRequests)
        .put(
            "listeners",
            new JSONObject()
                .put("battery", batteryListeners.size())
                .put("deviceState", stateListeners.size())
                .put("input", inputListeners.size())
                .put("engagement", engagementCallbacks.size()))
        .put("lastInput", lastInput);
  }

  /**
   * Sets the glasses' state ({@code batteryLevel}, {@code charging}, {@code active}, {@code
   * visualsOn}, {@code audioOn}) and tells the app's listeners, or presses the camera button
   * ({@code "action":"camera"}). Answers with {@link #describe}.
   */
  public JSONObject command(JSONObject payload) throws Exception {
    String action = payload.optString("action", "");
    if (action.equals("camera")) {
      camera();
    } else if (!action.isEmpty() && !action.equals("describe")) {
      throw new IllegalArgumentException("glasses: unknown action " + action);
    }
    boolean battery = false;
    if (payload.has("batteryLevel")) {
      int level = payload.getInt("batteryLevel");
      if (level < 0 || level > 100) throw new IllegalArgumentException("batteryLevel is 0-100");
      battery |= level != batteryLevel;
      batteryLevel = level;
    }
    if (payload.has("charging")) {
      boolean value = payload.getBoolean("charging");
      battery |= value != charging;
      charging = value;
    }
    if (battery) for (IBinder listener : batteryListeners) sendBattery(listener);
    if (payload.has("active")) {
      boolean value = payload.getBoolean("active");
      if (value != active) {
        active = value;
        for (IBinder listener : stateListeners) sendDeviceState(listener);
      }
    }
    boolean engagement = false;
    if (payload.has("visualsOn")) {
      boolean value = payload.getBoolean("visualsOn");
      engagement |= value != visualsOn;
      visualsOn = value;
    }
    if (payload.has("audioOn")) {
      boolean value = payload.getBoolean("audioOn");
      engagement |= value != audioOn;
      audioOn = value;
    }
    if (engagement) for (IBinder callback : engagementCallbacks) sendEngagement(callback);
    return describe();
  }

  /**
   * The glasses' camera button: {@code TOGGLE_APP_CAMERA} to the app's input event listeners, or,
   * with none, the activity it set as the input receiver started.
   */
  void camera() throws PendingIntent.CanceledException {
    if (!inputListeners.isEmpty()) {
      for (IBinder listener : inputListeners) sendInput(listener, INPUT_TOGGLE_APP_CAMERA);
      lastInput = "camera: " + inputListeners.size() + " listener(s)";
    } else if (inputReceiver != null) {
      inputReceiver.send();
      lastInput = "camera: input receiver started";
    } else {
      lastInput = "camera: no listener";
    }
  }

  private int engagementFlags() {
    return (visualsOn ? ENGAGEMENT_VISUALS_ON : 0) | (audioOn ? ENGAGEMENT_AUDIO_ON : 0);
  }

  // Calls into the app's listeners, as their AIDL proxies write them.

  private void sendBattery(IBinder listener) {
    call(
        listener,
        BATTERY_LISTENER,
        false,
        data -> {
          data.writeInt(1);
          int start = data.dataPosition();
          data.writeInt(0);
          data.writeInt(charging ? 1 : 0);
          data.writeInt(batteryLevel);
          sealParcelable(data, start);
        });
  }

  private void sendDeviceState(IBinder listener) {
    call(
        listener,
        STATE_LISTENER,
        false,
        data -> {
          data.writeInt(active ? STATE_ACTIVE : STATE_INACTIVE);
          data.writeInt(1);
          new Bundle().writeToParcel(data, 0);
        });
  }

  private void sendInput(IBinder listener, int action) {
    call(
        listener,
        INPUT_LISTENER,
        false,
        data -> {
          data.writeInt(1);
          int start = data.dataPosition();
          data.writeInt(0);
          data.writeInt(action);
          sealParcelable(data, start);
        });
  }

  private void sendEngagement(IBinder callback) {
    call(callback, ENGAGEMENT_CALLBACK, true, data -> data.writeInt(engagementFlags()));
  }

  private void sendPermissionAllowed(IBinder callback) {
    Intent prompt =
        new Intent()
            .setComponent(PERMISSION_PROMPT)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    PendingIntent intent =
        PendingIntent.getActivity(app, 0, prompt, PendingIntent.FLAG_IMMUTABLE);
    call(
        callback,
        PERMISSION_CALLBACK,
        false,
        data -> {
          data.writeInt(PERMISSION_ALLOWED);
          data.writeInt(1);
          intent.writeToParcel(data, 0);
        });
  }

  /** A stable-AIDL parcelable's size, written over the placeholder at {@code start}. */
  private static void sealParcelable(Parcel data, int start) {
    int end = data.dataPosition();
    data.setDataPosition(start);
    data.writeInt(end - start);
    data.setDataPosition(end);
  }

  private interface Writer {
    void write(Parcel data);
  }

  /** Calls the first method of the app's {@code descriptor} binder; a dead one is forgotten. */
  private void call(IBinder binder, String descriptor, boolean oneway, Writer writer) {
    Parcel data = Parcel.obtain();
    Parcel reply = oneway ? null : Parcel.obtain();
    try {
      data.writeInterfaceToken(descriptor);
      writer.write(data);
      binder.transact(
          IBinder.FIRST_CALL_TRANSACTION, data, reply, oneway ? IBinder.FLAG_ONEWAY : 0);
      if (reply != null) reply.readException();
    } catch (RemoteException | RuntimeException e) {
      System.err.println("glasses: " + descriptor + " call failed: " + e);
      forget(binder);
    } finally {
      data.recycle();
      if (reply != null) reply.recycle();
    }
  }

  private void forget(IBinder binder) {
    batteryListeners.remove(binder);
    stateListeners.remove(binder);
    inputListeners.remove(binder);
    engagementCallbacks.remove(binder);
  }

  private static void remove(List<IBinder> listeners, IBinder binder) {
    for (Iterator<IBinder> it = listeners.iterator(); it.hasNext(); ) {
      if (it.next() == binder) listeners.remove(binder);
    }
  }

  /** {@code IProjectedService}, version 1. */
  private final class ProjectedServiceBinder extends Binder {
    ProjectedServiceBinder() {
      attachInterface(null, SERVICE);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      if (code == INTERFACE_TRANSACTION) {
        reply.writeString(SERVICE);
        return true;
      }
      if (code == TRANSACTION_GET_INTERFACE_VERSION) {
        data.enforceInterface(SERVICE);
        reply.writeNoException();
        reply.writeInt(VERSION);
        return true;
      }
      if (code < REGISTER_INPUT_LISTENER || code > CLEAR_INPUT_RECEIVER) {
        return super.onTransact(code, data, reply, flags);
      }
      data.enforceInterface(SERVICE);
      switch (code) {
        case REGISTER_INPUT_LISTENER:
          add(inputListeners, data.readStrongBinder());
          break;
        case UNREGISTER_INPUT_LISTENER:
          remove(inputListeners, data.readStrongBinder());
          break;
        case ADD_WINDOW_FLAGS:
          windowFlags |= data.readInt();
          break;
        case CLEAR_WINDOW_FLAGS:
          windowFlags &= ~data.readInt();
          break;
        case IS_DISPLAY_CAPABLE:
          reply.writeNoException();
          reply.writeInt(1);
          return true;
        case REGISTER_STATE_LISTENER:
          {
            IBinder listener = data.readStrongBinder();
            if (add(stateListeners, listener)) {
              reply.writeNoException();
              sendDeviceState(listener);
              return true;
            }
            break;
          }
        case UNREGISTER_STATE_LISTENER:
          remove(stateListeners, data.readStrongBinder());
          break;
        case GET_AUDIO_DEVICE_IDS:
          reply.writeNoException();
          reply.writeIntArray(new int[0]);
          return true;
        case REGISTER_BATTERY_LISTENER:
          {
            IBinder listener = data.readStrongBinder();
            if (add(batteryListeners, listener)) {
              reply.writeNoException();
              sendBattery(listener);
              return true;
            }
            break;
          }
        case UNREGISTER_BATTERY_LISTENER:
          remove(batteryListeners, data.readStrongBinder());
          break;
        case LAUNCH_PERMISSION_REQUEST:
          {
            List<String> permissions = readPermissionRequest(data);
            IBinder callback = data.readStrongBinder();
            permissionRequests++;
            reply.writeNoException();
            System.err.println("glasses: projected permission request " + permissions);
            if (callback != null) sendPermissionAllowed(callback);
            return true;
          }
        case FINISH_PERMISSION_REQUEST:
          break;
        case SET_INPUT_RECEIVER:
          inputReceiver =
              data.readInt() != 0 ? PendingIntent.CREATOR.createFromParcel(data) : null;
          break;
        case CLEAR_INPUT_RECEIVER:
          inputReceiver = null;
          break;
        default:
          return super.onTransact(code, data, reply, flags);
      }
      reply.writeNoException();
      return true;
    }
  }

  /** {@code ProjectedPermissionRequestData}: its {@code permissions}, as a typed parcelable. */
  private static List<String> readPermissionRequest(Parcel data) {
    List<String> permissions = new ArrayList<>();
    if (data.readInt() == 0) return permissions;
    int start = data.dataPosition();
    int size = data.readInt();
    if (size >= 8) {
      String[] values = data.createStringArray();
      if (values != null) for (String value : values) permissions.add(value);
    }
    data.setDataPosition(start + size);
    return permissions;
  }

  private static boolean add(List<IBinder> listeners, IBinder binder) {
    if (binder == null || listeners.contains(binder)) return false;
    listeners.add(binder);
    return true;
  }

  /** {@code IEngagementModeService}, version 1: its callbacks hear the current flags at once. */
  private final class EngagementServiceBinder extends Binder {
    EngagementServiceBinder() {
      attachInterface(null, ENGAGEMENT);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      if (code == INTERFACE_TRANSACTION) {
        reply.writeString(ENGAGEMENT);
        return true;
      }
      if (code == TRANSACTION_GET_INTERFACE_VERSION) {
        data.enforceInterface(ENGAGEMENT);
        reply.writeNoException();
        reply.writeInt(VERSION);
        return true;
      }
      switch (code) {
        case REGISTER_ENGAGEMENT_CALLBACK:
          {
            data.enforceInterface(ENGAGEMENT);
            IBinder callback = data.readStrongBinder();
            if (add(engagementCallbacks, callback)) sendEngagement(callback);
            return true;
          }
        case UNREGISTER_ENGAGEMENT_CALLBACK:
          data.enforceInterface(ENGAGEMENT);
          remove(engagementCallbacks, data.readStrongBinder());
          return true;
        default:
          return super.onTransact(code, data, reply, flags);
      }
    }
  }
}
