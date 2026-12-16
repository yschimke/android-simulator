package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/**
 * Services between the device's apps ({@code --app phone:a.apk --app phone:b.apk}), each in a
 * simulator of its own. An app's {@code startService}, {@code startForegroundService}, {@code
 * stopService}, {@code bindService} and {@code unbindService} naming another app's service go over
 * the {@link DeviceBus} to that app, whose simulator runs the service:
 *
 * <ul>
 *   <li>a start or stop is the owning app's own, so the service is created, gets {@code
 *       onStartCommand} and is destroyed there as it would be for that app;
 *   <li>a bind makes the owning app bind the service, and hands the caller's connection a binder
 *       that carries each {@code transact} to the service's: the call's {@link Parcel} is
 *       marshalled, the service's binder runs it on the owning app's main thread, and its reply
 *       comes back. AIDL interfaces and {@code Messenger}s work so; a binder object inside a call
 *       (a callback, a {@code replyTo} messenger) reaches the app it came from ({@link
 *       BinderParcels}), and a {@code ParcelFileDescriptor} is the same file there
 *       ({@code SimulatorShadowParcelFileDescriptor}).
 * </ul>
 *
 * <p>The caller waits up to ten seconds for each answer, but not for a {@code FLAG_ONEWAY} call;
 * a service whose app is gone fails its calls with {@link DeadObjectException}.
 */
public final class DeviceServices {

  private static final String START = "serviceStart";
  private static final String STOP = "serviceStop";
  private static final String BIND = "serviceBind";
  private static final String UNBIND = "serviceUnbind";
  private static final String TRANSACT = "serviceTransact";
  private static final long TIMEOUT_S = 10;

  private static volatile Application app;

  /** This app's connections to other apps' services: the owning app and the binding there. */
  private static final Map<ServiceConnection, Binding> outgoing = new ConcurrentHashMap<>();

  private static final AtomicLong nextBinding = new AtomicLong(1);

  /** The bindings other apps made to this app's services, by their id. */
  private static final Map<String, Served> served = new ConcurrentHashMap<>();

  /** A connection of this app's to another app's service, and what binding it again takes. */
  private static final class Binding {
    final String owner;
    final long id;
    final Intent intent;
    final int flags;
    final Executor deliver;
    /** Set once connected; the binder the connection holds. */
    volatile ComponentName component;

    volatile Remote remote;

    Binding(String owner, long id, Intent intent, int flags, Executor deliver) {
      this.owner = owner;
      this.id = id;
      this.intent = intent;
      this.flags = flags;
      this.deliver = deliver;
    }
  }

  private static final class Served {
    final ServiceConnection connection;
    final Intent intent;
    volatile IBinder binder;

    Served(ServiceConnection connection, Intent intent) {
      this.connection = connection;
      this.intent = intent;
    }
  }

  // -----------------------------------------------------------------------------------------------
  // The calling app

  /**
   * Routes the app's service calls from its {@code Application.onCreate} on, before it joins the
   * bus ({@link #serve}): a service it starts there in another of its processes runs there.
   */
  public static void install(Application application) {
    if (app == null) app = application;
  }

  /** The other app of the device whose service [service] names, or null. */
  public static String ownerOf(Intent service) {
    if (app == null || !DeviceBus.enabled() || service == null) return null;
    ComponentName component = service.getComponent();
    String pkg = component != null ? component.getPackageName() : service.getPackage();
    if (pkg != null && pkg.equals(app.getPackageName())) {
      // One of the app's own services, declared in another of its processes (android:process).
      return AppProcesses.multi() ? AppProcesses.elsewhere(serviceInfo(service)) : null;
    }
    if (pkg == null || !DevicePeers.isPeer(pkg)) return null;
    // Another app's service declared in another of its processes: that process runs it, and is
    // called directly, so the service sees this app as its caller.
    return AppProcesses.peerAddress(serviceInfo(service), pkg);
  }

  /** The manifest's entry for the service [service] names or resolves to; null when none. */
  private static android.content.pm.ServiceInfo serviceInfo(Intent service) {
    android.content.pm.PackageManager pm = app.getPackageManager();
    try {
      if (service.getComponent() != null) return pm.getServiceInfo(service.getComponent(), 0);
      android.content.pm.ResolveInfo resolved = pm.resolveService(service, 0);
      return resolved == null ? null : resolved.serviceInfo;
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return null;
    }
  }

  /**
   * Refuses, as the system does with a {@code SecurityException}, a call into another app's service
   * that is not exported, or whose {@code android:permission} this app does not hold.
   */
  private static void checkAccess(Intent service, String action) {
    android.content.pm.PackageManager pm = app.getPackageManager();
    android.content.pm.ServiceInfo info = null;
    try {
      if (service.getComponent() != null) {
        info = pm.getServiceInfo(service.getComponent(), 0);
      } else {
        android.content.pm.ResolveInfo resolved = pm.resolveService(service, 0);
        info = resolved == null ? null : resolved.serviceInfo;
      }
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      // Not in its manifest: the owning app answers that.
    }
    // Another of the app's own processes: the same uid, so nothing is refused.
    if (info == null || info.packageName.equals(app.getPackageName())) return;
    String name = info.packageName + "/" + info.name;
    if (!info.exported) {
      throw new SecurityException(
          "Not allowed to " + action + " service " + service + ": " + name + " is not exported");
    }
    if (info.permission != null
        && app.checkSelfPermission(info.permission)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException(
          "Not allowed to " + action + " service " + service + " without permission "
              + info.permission);
    }
  }

  /** {@code startService} / {@code startForegroundService} of another app's service. */
  public static ComponentName start(Intent service, boolean foreground) {
    checkAccess(service, "start");
    JSONObject request =
        new Protocol.Json()
            .put("intent", AndroidValues.intent(service))
            .put("foreground", foreground)
            .object();
    if (!DeviceBus.joined()) {
      // From the app's Application.onCreate, before it joins the bus: sent once it has, and
      // named at once as the system would name it.
      DeviceBus.request(ownerOf(service), START, request, true);
      android.content.pm.ServiceInfo info = serviceInfo(service);
      return info != null
          ? new ComponentName(info.packageName, info.name)
          : service.getComponent();
    }
    JSONObject answer = ask(ownerOf(service), START, request);
    String component = answer == null ? null : Protocol.string(answer, "component");
    return component == null ? null : ComponentName.unflattenFromString(component);
  }

  /** {@code stopService} of another app's service. */
  public static boolean stop(Intent service) {
    checkAccess(service, "stop");
    if (!DeviceBus.joined()) {
      // Before the app joins the bus nothing it started elsewhere is running yet; the stop
      // follows its start there.
      DeviceBus.request(
          ownerOf(service),
          STOP,
          new Protocol.Json().put("intent", AndroidValues.intent(service)).object(),
          true);
      return false;
    }
    JSONObject answer =
        ask(ownerOf(service), STOP, new Protocol.Json().put("intent", AndroidValues.intent(service)).object());
    return answer != null && answer.optBoolean("stopped");
  }

  /**
   * {@code bindService} to another app's service: true at once, as a device answers, and the
   * [connection] hears of it on [executor] (the main thread when null) once the owning app has
   * bound it.
   */
  public static boolean bind(
      Intent service, ServiceConnection connection, int flags, Executor executor) {
    checkAccess(service, "bind to");
    Executor deliver =
        executor != null ? executor : new Handler(Looper.getMainLooper())::post;
    connect(connection, ownerOf(service), new Intent(service), flags, deliver);
    return true;
  }

  /**
   * Binds another app's [service] as the system binds it for itself: a credential provider's
   * {@code CredentialProviderService}, which only a holder of {@code
   * BIND_CREDENTIAL_PROVIDER_SERVICE} (the system) may bind, so no access check. False when no
   * other app of the device owns it. [connection] hears of it on [executor] (the main thread when
   * null).
   */
  public static boolean bindAsSystem(
      Intent service, ServiceConnection connection, Executor executor) {
    String owner = ownerOf(service);
    if (owner == null) return false;
    Executor deliver =
        executor != null ? executor : new Handler(Looper.getMainLooper())::post;
    connect(connection, owner, new Intent(service), android.content.Context.BIND_AUTO_CREATE, deliver);
    return true;
  }

  /** Binds [connection] to [owner]'s service: anew, or again once its process restarted. */
  private static void connect(
      ServiceConnection connection, String owner, Intent service, int flags, Executor deliver) {
    long id = nextBinding.getAndIncrement();
    Binding binding = new Binding(owner, id, service, flags, deliver);
    outgoing.put(connection, binding);
    DeviceBus.request(
            owner,
            BIND,
            new Protocol.Json()
                .put("id", id)
                .put("intent", AndroidValues.intent(service))
                .put("flags", flags)
                .object(),
            true)
        .thenAccept(
            answer -> {
              String name = Protocol.string(answer, "component");
              if (name == null) return;
              ComponentName component = ComponentName.unflattenFromString(name);
              deliver.execute(
                  () -> {
                    if (outgoing.get(connection) != binding) return;
                    binding.component = component;
                    if (answer.optBoolean("nullBinding")) {
                      connection.onNullBinding(component);
                    } else {
                      binding.remote = new Remote(owner, id, Protocol.string(answer, "token"));
                      connection.onServiceConnected(component, binding.remote);
                    }
                  });
            });
  }

  /**
   * What orders a oneway call into this app's service: the service's binder itself, which every
   * binding to it and every reference passed on ({@link BinderParcels}) shares, so its oneway calls
   * run one at a time whichever way they came.
   */
  private static Object orderOf(String from, JSONObject body) {
    Served binding = served.get(from + "/" + body.optLong("id"));
    IBinder binder = binding == null ? null : binding.binder;
    return binder != null ? binder : "service:" + from + "/" + body.optLong("id");
  }

  /**
   * [gone], an app or process whose JVM ended, as the binder driver reports a process's death: its
   * services' binders this app holds die (their {@code linkToDeath} recipients hear {@code
   * binderDied}), each connection to one hears {@code onServiceDisconnected}, and one bound with
   * {@code BIND_AUTO_CREATE} is bound again, which starts the process again where it can be, and
   * hears {@code onServiceConnected} once more. The bindings [gone] made to this app's services
   * are unbound, as the system unbinds a dead client's.
   */
  private static void gone(String gone) {
    for (Map.Entry<ServiceConnection, Binding> e : outgoing.entrySet()) {
      Binding binding = e.getValue();
      if (!binding.owner.equals(gone)) continue;
      ServiceConnection connection = e.getKey();
      Remote remote = binding.remote;
      if (remote != null) {
        // Dead before its recipients hear it: isBinderAlive() and a call on it say so from now.
        remote.dead = true;
        BinderParcels.died(remote);
      }
      ComponentName component = binding.component;
      binding.deliver.execute(
          () -> {
            if (outgoing.get(connection) != binding) return;
            if (component != null) connection.onServiceDisconnected(component);
            // Unbound (or bound anew) from onServiceDisconnected: the client let it go.
            if (outgoing.get(connection) != binding) return;
            if ((binding.flags & android.content.Context.BIND_AUTO_CREATE) != 0) {
              connect(connection, binding.owner, binding.intent, binding.flags, binding.deliver);
            } else {
              outgoing.remove(connection);
            }
          });
    }
    Application current = app;
    if (current == null) return;
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              for (String key : new java.util.ArrayList<>(served.keySet())) {
                if (!key.startsWith(gone + "/")) continue;
                Served binding = served.remove(key);
                if (binding == null) continue;
                current.unbindService(binding.connection);
                Navigator navigator = Navigator.current();
                if (navigator != null && binding.binder != null) {
                  navigator.unbindService(binding.intent);
                }
              }
            });
  }

  /** {@code unbindService}: true when [connection] was bound to another app's service. */
  public static boolean unbind(ServiceConnection connection) {
    Binding binding = outgoing.remove(connection);
    if (binding == null) return false;
    DeviceBus.request(binding.owner, UNBIND, new Protocol.Json().put("id", binding.id).object());
    return true;
  }

  /**
   * Another app's service binder, as this app holds it: each {@code transact} runs on the service's
   * own binder in its app, its {@link Parcel}s marshalled each way.
   */
  static final class Remote extends Binder {
    private final String owner;
    private final long id;

    /**
     * The service's binder as the owning app exported it ({@link BinderParcels}): what this one is,
     * passed on to a third app, so that app's calls reach the service as its own.
     */
    final String token;

    Remote(String owner, long id, String token) {
      this.owner = owner;
      this.id = id;
      this.token = token;
    }

    /** Set when the service's process died ({@link #gone}). */
    volatile boolean dead;

    @Override
    public boolean isBinderAlive() {
      return !dead;
    }

    @Override
    public boolean pingBinder() {
      return !dead;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      if (dead) throw new DeadObjectException(owner + " died");
      Protocol.Json call = new Protocol.Json().put("id", id).put("code", code).put("flags", flags);
      BinderParcels.put(call, data, owner);
      java.util.concurrent.CompletableFuture<JSONObject> answer =
          DeviceBus.request(owner, TRANSACT, call.object());
      // A oneway call does not wait for the service, as on a device.
      if ((flags & IBinder.FLAG_ONEWAY) != 0) return true;
      return BinderParcels.answered(owner, answer, reply);
    }
  }

  private static JSONObject ask(String owner, String op, JSONObject body) {
    DeviceBus.awaitRunning(owner);
    try {
      return DeviceBus.request(owner, op, body).get(TIMEOUT_S, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (ExecutionException e) {
      // What the owner answered with, or that it left.
      throw new IllegalStateException(BusError.of(e).getMessage(), e.getCause());
    } catch (TimeoutException e) {
      throw new IllegalStateException(owner + " did not answer " + op + ": " + e, e);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // The app whose service it is

  /** Runs the other apps' starts, stops, binds and calls of this app's services. */
  static void serve(Application app) {
    DeviceServices.app = app;
    DeviceBus.onGone(DeviceServices::gone);
    AppProcesses.serve();
    BinderParcels.serve(app);
    PendingIntentTokens.serve(app);
    PendingIntentRecords.serve(app);
    DeviceBus.on(
        START,
        (from, body, reply) -> {
          Intent intent = AndroidValues.intent(body, "intent");
          ComponentName started =
              body.optBoolean("foreground")
                  ? app.startForegroundService(intent)
                  : app.startService(intent);
          reply.send(
              new Protocol.Json()
                  .put("component", started == null ? null : started.flattenToString())
                  .object());
        });
    DeviceBus.on(
        STOP,
        (from, body, reply) -> {
          Intent intent = AndroidValues.intent(body, "intent");
          // Whether it was running, which is what a device answers; Robolectric answers false.
          Navigator navigator = Navigator.current();
          boolean running = navigator != null && navigator.isStarted(intent);
          boolean stopped = app.stopService(intent);
          reply.send(new Protocol.Json().put("stopped", running || stopped).object());
        });
    DeviceBus.on(
        BIND,
        (from, body, reply) -> {
          String key = from + "/" + body.getLong("id");
          Intent intent = AndroidValues.intent(body, "intent");
          boolean[] answered = {false};
          ServiceConnection connection =
              new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                  // The service's own binder: created and onBind run now, as a device does
                  // before connecting, and a null one is a null binding.
                  IBinder real = Navigator.materialize(binder);
                  Served binding = served.get(key);
                  if (binding != null) binding.binder = real;
                  if (answered[0]) return;
                  answered[0] = true;
                  reply.send(
                      new Protocol.Json()
                          .put("component", name.flattenToString())
                          .put("nullBinding", real == null)
                          .put("token", real == null ? null : BinderParcels.export(real))
                          .object());
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                  Served binding = served.get(key);
                  if (binding != null) binding.binder = null;
                }

                @Override
                public void onNullBinding(ComponentName name) {
                  if (answered[0]) return;
                  answered[0] = true;
                  reply.send(
                      new Protocol.Json()
                          .put("component", name.flattenToString())
                          .put("nullBinding", true)
                          .object());
                }
              };
          served.put(key, new Served(connection, intent));
          if (!app.bindService(intent, connection, body.optInt("flags"))) {
            served.remove(key);
            reply.fail(
                BusError.illegalState("no service of " + app.getPackageName() + " for " + intent));
          }
        });
    DeviceBus.on(
        UNBIND,
        (from, body, reply) -> {
          Served binding = served.remove(from + "/" + body.getLong("id"));
          if (binding != null) {
            app.unbindService(binding.connection);
            // The service's last binding gone: onUnbind, and destroyed unless it was started.
            Navigator navigator = Navigator.current();
            if (navigator != null && binding.binder != null) navigator.unbindService(binding.intent);
          }
          reply.send(new JSONObject());
        });
    // On a binder thread, as a device runs a call into a service: a service method that calls a
    // callback which calls the service again does not wait on its own main thread. A binding's
    // oneway calls run one at a time, in order.
    DeviceBus.onBinderThread(
        TRANSACT,
        (from, body, reply) -> {
          Served binding = served.get(from + "/" + body.getLong("id"));
          IBinder binder = binding == null ? null : binding.binder;
          if (binder == null) {
            reply.fail(BusError.illegalState("the service is not bound"));
            return;
          }
          // The caller's identity, as the binder gives it: Binder.getCallingUid() is its uid. A
          // binder in the call (a callback, a replyTo) is the caller's, reached through it.
          reply.send(BinderParcels.run(binder, from, body));
        },
        (from, body) ->
            (body.optInt("flags") & IBinder.FLAG_ONEWAY) != 0
                ? orderOf(from, body)
                : null);
  }

  private DeviceServices() {}
}
