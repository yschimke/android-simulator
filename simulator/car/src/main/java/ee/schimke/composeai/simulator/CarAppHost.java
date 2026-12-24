package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.widget.Toast;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.function.Consumer;

/**
 * A car's template host, as Android Auto or Android Automotive OS's templates host drive a Car App
 * Library app: binds the app's {@code CarAppService} by its {@code androidx.car.app.CarAppService}
 * action and speaks its AIDL ({@code ICarApp}) in process — the handshake, {@code onAppCreate} with
 * a host of its own ({@code ICarHost}, {@code IAppHost}), the start / resume lifecycle, then the
 * {@code IAppManager}'s template — and hands each template to {@link Listener}.
 *
 * <p>Everything crosses as the library's own {@code Bundleable}s, built and read with the app's car
 * app classes, reflectively: this class links against none of them, so it works with whatever
 * version the app ships. The app's screen stack calls {@code invalidate()} on the host when it
 * changes, which asks for the template again.
 *
 * <p>Not simulated: the navigation and map surfaces ({@code setSurfaceCallback}), location, the
 * microphone, alerts, and a host validator that checks the host's signature (the host's package is
 * {@link #HOST_PACKAGE}, which an allow-list of known hosts rejects).
 */
final class CarAppHost {

  interface Listener {
    /** The app's current template ({@code androidx.car.app.model.Template}), or [error]. */
    void template(Object template, String error);
  }

  /**
   * A screen the host shows in place of the app's: the navigation or phone app another car app's
   * {@code startCarApp} opens, which a car's host owns. Back or its end action returns to the app.
   */
  static final class HostScreen {
    final String title;
    final String detail;
    final String end;

    HostScreen(String title, String detail, String end) {
      this.title = title;
      this.detail = detail;
      this.end = end;
    }
  }

  static final String SERVICE_ACTION = "androidx.car.app.CarAppService";
  /** {@code CarContext.ACTION_NAVIGATE}: a navigation app's {@code geo:} intent. */
  static final String ACTION_NAVIGATE = "androidx.car.app.action.NAVIGATE";
  /** The package the handshake names as the host. */
  static final String HOST_PACKAGE = "ee.schimke.composeai.simulator.carhost";

  private static final String CAR = "androidx.car.app.";

  private final Application app;
  private final Navigator navigator;
  private final ComponentName component;
  private final Listener listener;
  private Object carApp;
  private Object appManager;
  private HostScreen hostScreen;
  private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
  private final IBinder appHostBinder = new Binder();
  private final IBinder constraintsHostBinder = new Binder();
  private final IBinder navigationHostBinder = new Binder();
  private final IBinder hardwareHostBinder = new Binder();
  private final IBinder carHostBinder = new Binder();

  CarAppHost(Application app, Navigator navigator, ComponentName component, Listener listener) {
    this.app = app;
    this.navigator = navigator;
    this.component = component;
    this.listener = listener;
  }

  /** The app's first {@code CarAppService}, or null when it has none. */
  static ComponentName find(Application app) {
    Intent intent = new Intent(SERVICE_ACTION).setPackage(app.getPackageName());
    List<ResolveInfo> found =
        app.getPackageManager().queryIntentServices(intent, PackageManager.GET_META_DATA);
    if (found == null || found.isEmpty()) return null;
    return new ComponentName(
        found.get(0).serviceInfo.packageName, found.get(0).serviceInfo.name);
  }

  ComponentName component() {
    return component;
  }

  /** Binds the service and creates, starts and resumes its session; then asks for a template. */
  void start() {
    try {
      IBinder binder = navigator.bindForHost(new Intent(SERVICE_ACTION).setComponent(component));
      if (binder == null) throw new IllegalStateException(component + " returned no binder");
      carApp = asInterface("ICarApp", binder);
      allowThisHost(binder);
      int level = latestApiLevel();
      Object handshake =
          load("HandshakeInfo")
              .getConstructor(String.class, int.class)
              .newInstance(HOST_PACKAGE, level);
      call(carApp, "onHandshakeCompleted", bundleable(handshake), callback("handshake", null));
      attachHosts();
      Intent intent = new Intent(SERVICE_ACTION).setComponent(component);
      call(
          carApp,
          "onAppCreate",
          carHost(),
          intent,
          app.getResources().getConfiguration(),
          callback("onAppCreate", null));
      call(carApp, "onAppStart", callback("onAppStart", null));
      call(carApp, "onAppResume", callback("onAppResume", null));
      call(
          carApp,
          "getManager",
          "app",
          callback(
              "getManager",
              manager -> {
                appManager = manager;
                refresh();
              }));
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /**
   * Makes the app's binder accept this host. An app's validator allow-lists the signed Android Auto
   * and AAOS hosts by package and certificate, which the simulator's is neither; the library's
   * {@code CarAppBinder} caches the validator it gets from {@code createHostValidator()}, so
   * putting {@code HostValidator.ALLOW_ALL_HOSTS_VALIDATOR} there first means no app needs a
   * simulator-only build. Best effort: a library without that field keeps its own validator.
   */
  private void allowThisHost(IBinder binder) {
    try {
      Object allowAll = load("validation.HostValidator").getField("ALLOW_ALL_HOSTS_VALIDATOR").get(null);
      java.lang.reflect.Field field = binder.getClass().getDeclaredField("mHostValidator");
      field.setAccessible(true);
      field.set(binder, allowAll);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("car: host validator left as the app's: " + e);
    }
  }

  /** Asks the app for its current template. */
  void refresh() {
    if (hostScreen != null) {
      listener.template(hostScreen, null);
      return;
    }
    if (appManager == null) return;
    try {
      Object direct = topTemplate();
      if (direct != null) {
        listener.template(direct, null);
        return;
      }
      call(
          appManager,
          "getTemplate",
          callback(
              "getTemplate",
              wrapper -> {
                try {
                  listener.template(wrapper.getClass().getMethod("getTemplate").invoke(wrapper), null);
                } catch (ReflectiveOperationException e) {
                  listener.template(null, describe(e));
                }
              }));
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** Leaves the host's own screen ({@link HostScreen}) for the app's template. */
  void endHostScreen() {
    hostScreen = null;
    refresh();
  }

  /**
   * {@code CarContext.startCarApp}, as a car's host answers it: an intent for the app's own car app
   * goes to its session's {@code onNewIntent}; {@code ACTION_NAVIGATE} (a {@code geo:} URI) opens
   * the car's navigation app, and {@code ACTION_DIAL} / {@code ACTION_CALL} (a {@code tel:} URI)
   * its phone app, which the simulator shows as a screen of its own naming the destination or
   * number; anything else starts as an activity, and throws, as a host's refusal does, when nothing
   * handles it. Each is a {@code car} event, {@code op: "startCarApp"}.
   */
  private void startCarApp(Intent intent) throws ReflectiveOperationException {
    String action = intent.getAction();
    android.net.Uri data = intent.getData();
    String scheme = data == null ? null : data.getScheme();
    ComponentName target = intent.getComponent();
    String handled;
    if (component.equals(target)
        || (SERVICE_ACTION.equals(action) && app.getPackageName().equals(intent.getPackage()))) {
      handled = "newIntent";
      call(carApp, "onNewIntent", intent, callback("onNewIntent", null));
    } else if (ACTION_NAVIGATE.equals(action)
        || (Intent.ACTION_VIEW.equals(action) && "geo".equals(scheme))) {
      handled = "navigation";
      show(new HostScreen("Navigation", "Navigating to " + destination(data), "End navigation"));
    } else if ((Intent.ACTION_DIAL.equals(action) || Intent.ACTION_CALL.equals(action))
        && "tel".equals(scheme)) {
      handled = "phone";
      show(new HostScreen("Phone", "Calling " + data.getSchemeSpecificPart(), "End call"));
    } else {
      handled = "activity";
      navigator.startActivity(intent, -1);
    }
    System.err.println("car: startCarApp " + handled + ": " + intent.toUri(0));
    navigator
        .protocol()
        .event(
            "car",
            new Protocol.Json()
                .put("op", "startCarApp")
                .put("handled", handled)
                .put("action", action)
                .put("data", data == null ? null : data.toString())
                .object());
  }

  private void show(HostScreen screen) {
    hostScreen = screen;
    main.post(this::refresh);
  }

  /**
   * A {@code geo:} URI's destination, as a navigation app reads it: the {@code q} query (a place or
   * {@code lat,lng}) when there is one, else the coordinates.
   */
  static String destination(android.net.Uri geo) {
    if (geo == null) return "(no destination)";
    String part = geo.getSchemeSpecificPart();
    if (part == null) return geo.toString();
    int query = part.indexOf('?');
    if (query >= 0) {
      for (String pair : part.substring(query + 1).split("&")) {
        if (pair.startsWith("q=")) return android.net.Uri.decode(pair.substring(2));
      }
      part = part.substring(0, query);
    }
    return part;
  }

  /** The car's back button: the app's screen stack pops, or its own back callback runs. */
  void back() {
    if (hostScreen != null) {
      endHostScreen();
      return;
    }
    if (appManager == null) return;
    try {
      call(appManager, "onBackPressed", callback("onBackPressed", null));
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code OnClickDelegate.sendClick}, as a tap on a row, grid item or action does. */
  void click(Object onClickDelegate) {
    if (onClickDelegate == null) return;
    try {
      onClickDelegate
          .getClass()
          .getMethod("sendClick", load("OnDoneCallback"))
          .invoke(onClickDelegate, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code OnSelectedDelegate.sendSelected}, as a tap on a row of a selectable list does. */
  void select(Object delegate, int index) {
    if (delegate == null) return;
    try {
      delegate
          .getClass()
          .getMethod("sendSelected", int.class, load("OnDoneCallback"))
          .invoke(delegate, index, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code OnCheckedChangeDelegate.sendCheckedChange}, as a tap on a row's toggle does. */
  void checkedChange(Object delegate, boolean checked) {
    if (delegate == null) return;
    try {
      delegate
          .getClass()
          .getMethod("sendCheckedChange", boolean.class, load("OnDoneCallback"))
          .invoke(delegate, checked, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code TabCallbackDelegate.sendTabSelected}, as tapping a tab in {@code TabTemplate} does. */
  void selectTab(Object delegate, String contentId) {
    if (delegate == null || contentId == null) return;
    try {
      delegate
          .getClass()
          .getMethod("sendTabSelected", String.class, load("OnDoneCallback"))
          .invoke(delegate, contentId, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code SearchCallbackDelegate.sendSearchTextChanged}. */
  void searchTextChanged(Object delegate, String query) {
    if (delegate == null) return;
    try {
      delegate
          .getClass()
          .getMethod("sendSearchTextChanged", String.class, load("OnDoneCallback"))
          .invoke(delegate, query == null ? "" : query, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code SearchCallbackDelegate.sendSearchSubmitted}. */
  void searchSubmitted(Object delegate, String query) {
    if (delegate == null) return;
    try {
      delegate
          .getClass()
          .getMethod("sendSearchSubmitted", String.class, load("OnDoneCallback"))
          .invoke(delegate, query == null ? "" : query, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code InputCallbackDelegate.sendInputTextChanged}. */
  void inputTextChanged(Object delegate, String text) {
    if (delegate == null) return;
    try {
      delegate
          .getClass()
          .getMethod("sendInputTextChanged", String.class, load("OnDoneCallback"))
          .invoke(delegate, text == null ? "" : text, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /** {@code InputCallbackDelegate.sendInputSubmitted}. */
  void inputSubmitted(Object delegate, String text) {
    if (delegate == null) return;
    try {
      delegate
          .getClass()
          .getMethod("sendInputSubmitted", String.class, load("OnDoneCallback"))
          .invoke(delegate, text == null ? "" : text, onDone());
    } catch (ReflectiveOperationException | RuntimeException e) {
      listener.template(null, describe(e));
    }
  }

  /**
   * Reads a {@code ListDelegate}'s items, as a host does for a {@code SectionedItemTemplate}'s
   * sections: from the app's own list where the library keeps it as this expects, and else as a host
   * asks for them. The second goes through the library's serialization, which Robolectric's {@code
   * __robo_data__} field on a {@code CarSpan} fails (as in {@link #topTemplate}).
   */
  List<Object> readListDelegate(Object listDelegate) {
    List<Object> out = new java.util.ArrayList<>();
    if (listDelegate == null) return out;
    List<Object> own = CarValues.ownItems(listDelegate);
    if (own != null) return own;
    try {
      int size = (int) listDelegate.getClass().getMethod("getSize").invoke(listDelegate);
      if (size <= 0) return out;
      Class<?> onDoneType = load("OnDoneCallback");
      Object cb =
          Proxy.newProxyInstance(
              onDoneType.getClassLoader(),
              new Class<?>[] {onDoneType},
              (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                  return objectMethod(proxy, method, args);
                }
                out.addAll(CarValues.deliveredItems(method.getName(), args));
                return null;
              });
      listDelegate
          .getClass()
          .getMethod("requestItemRange", int.class, int.class, onDoneType)
          .invoke(listDelegate, 0, size - 1, cb);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("car: failed to read a section's items: " + describe(e));
    }
    return out;
  }

  /** Stops the session and lets the service go, as leaving the car app does. */
  void stop() {
    if (carApp == null) return;
    try {
      call(carApp, "onAppPause", callback("onAppPause", null));
      call(carApp, "onAppStop", callback("onAppStop", null));
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      // Already gone.
    }
    navigator.unbindService(new Intent(SERVICE_ACTION).setComponent(component));
    carApp = null;
    appManager = null;
  }

  // ---------------------------------------------------------------------------------------------
  // The host's side of the AIDL

  /** {@code AppInfo.getLatestCarAppApiLevel()}, the level the host claims; 1 if unknown. */
  private int latestApiLevel() {
    int[] level = {1};
    try {
      call(
          carApp,
          "getAppInfo",
          callback(
              "getAppInfo",
              info -> {
                try {
                  level[0] = (int) info.getClass().getMethod("getLatestCarAppApiLevel").invoke(info);
                } catch (ReflectiveOperationException ignored) {
                  // Level 1 is every app's floor.
                }
              }));
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      // Level 1.
    }
    return level[0];
  }

  /** {@code ICarHost}: returns each car host binder, handles {@code startCarApp} and finish. */
  private Object carHost() throws ClassNotFoundException {
    Class<?> type = load("ICarHost");
    Object host =
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "getHost":
                  return hostBinder(args != null && args.length > 0 ? (String) args[0] : null);
                case "startCarApp":
                  startCarApp((Intent) args[0]);
                  return null;
                case "finish":
                  System.err.println("car: the app finished its session");
                  return null;
                case "asBinder":
                  return carHostBinder;
                default:
                  return objectMethod(proxy, method, args);
              }
            });
    return host;
  }

  private IBinder hostBinder(String type) {
    if (type == null) return null;
    switch (type) {
      case "app":
        return appHostBinder;
      case "constraints":
        return constraintsHostBinder;
      case "navigation":
        return navigationHostBinder;
      case "hardware":
        return hardwareHostBinder;
      default:
        return null;
    }
  }

  /** Standard {@code ConstraintManager} content limits (matching Android Auto / AAOS defaults). */
  static int contentLimit(int type) {
    return CarTextFormat.contentLimit(type);
  }

  /**
   * Attaches local host binders ({@code IAppHost}, {@code IConstraintHost}, {@code
   * INavigationHost}, {@code ICarHardwareHost}) so the library's {@code Stub.asInterface} finds
   * each locally.
   */
  private void attachHosts() throws ReflectiveOperationException {
    Class<?> type = load("IAppHost");
    IInterface host =
        (IInterface)
            Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> {
                  switch (method.getName()) {
                    case "invalidate":
                      main.post(this::refresh);
                      return null;
                    case "showToast":
                      Toast.makeText(app, (CharSequence) args[0], (int) args[1]).show();
                      return null;
                    case "setSurfaceCallback":
                      System.err.println(
                          "car: a surface (navigation / map) template is not simulated");
                      return null;
                    case "asBinder":
                      return appHostBinder;
                    case "openMicrophone":
                    case "showAlert":
                    case "dismissAlert":
                    case "sendLocation":
                      System.err.println("car: " + method.getName() + " is not simulated");
                      return null;
                    default:
                      return objectMethod(proxy, method, args);
                  }
                });
    ((Binder) appHostBinder)
        .attachInterface(host, (String) type.getField("DESCRIPTOR").get(null));

    attachOptionalHost(
        "constraints.IConstraintHost",
        constraintsHostBinder,
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "getContentLimit":
              return contentLimit(args != null && args.length > 0 ? (int) args[0] : 0);
            case "isAppDrivenRefreshEnabled":
              return true;
            case "asBinder":
              return constraintsHostBinder;
            default:
              return objectMethod(proxy, method, args);
          }
        });

    attachOptionalHost(
        "navigation.INavigationHost",
        navigationHostBinder,
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "navigationStarted":
            case "navigationEnded":
            case "updateTrip":
              navigator
                  .protocol()
                  .event("car", new Protocol.Json().put("op", method.getName()).object());
              return null;
            case "asBinder":
              return navigationHostBinder;
            default:
              return objectMethod(proxy, method, args);
          }
        });

    attachOptionalHost(
        "hardware.ICarHardwareHost",
        hardwareHostBinder,
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "getCarHardwareResult":
            case "subscribeCarHardwareResult":
            case "unsubscribeCarHardwareResult":
              return null;
            case "asBinder":
              return hardwareHostBinder;
            default:
              return objectMethod(proxy, method, args);
          }
        });
  }

  private void attachOptionalHost(
      String simpleName, IBinder binder, java.lang.reflect.InvocationHandler handler) {
    try {
      Class<?> iface = load(simpleName);
      IInterface proxy =
          (IInterface) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, handler);
      ((Binder) binder).attachInterface(proxy, (String) iface.getField("DESCRIPTOR").get(null));
    } catch (ReflectiveOperationException ignored) {
      // Optional host interface not present in older Car App Library versions.
    }
  }

  /**
   * The top screen's template, from the app's own public API: the service's current session, its
   * {@code CarContext}'s {@code ScreenManager}, and the top {@code Screen}'s {@code
   * onGetTemplate()}; null when any is missing, and the app's own {@code getTemplate} is asked
   * instead. That one serializes every template field by reflection, which fails on a {@code
   * CarSpan}: Robolectric instruments the framework's {@code CharacterStyle}, the span's base, with
   * a public transient {@code __robo_data__} the serializer cannot tell from app data. Everything
   * the host reads is a getter on the template, which the app's own objects answer as the copies
   * would.
   */
  private Object topTemplate() {
    try {
      Object service = navigator.runningService(component);
      if (service == null) return null;
      Object session = service.getClass().getMethod("getCurrentSession").invoke(service);
      if (session == null) return null;
      Object carContext = session.getClass().getMethod("getCarContext").invoke(session);
      Object screens =
          carContext
              .getClass()
              .getMethod("getCarService", Class.class)
              .invoke(carContext, load("ScreenManager"));
      Object top = screens.getClass().getMethod("getTop").invoke(screens);
      if (top == null) return null;
      return load("Screen").getMethod("onGetTemplate").invoke(top);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("car: no direct template: " + e);
      return null;
    }
  }

  /** An {@code IOnDoneCallback} that hands a success's value to [onSuccess] and logs a failure. */
  private Object callback(String call, Consumer<Object> onSuccess) throws ClassNotFoundException {
    Class<?> type = load("IOnDoneCallback");
    IBinder binder = new Binder();
    return Proxy.newProxyInstance(
        type.getClassLoader(),
        new Class<?>[] {type},
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "onSuccess":
              if (onSuccess != null) onSuccess.accept(unwrap(args[0]));
              return null;
            case "onFailure":
              Object failure = unwrap(args[0]);
              String message = "car: " + call + " failed: " + describeFailure(failure);
              System.err.println(message);
              if (onSuccess != null) listener.template(null, message);
              return null;
            case "asBinder":
              return binder;
            default:
              return objectMethod(proxy, method, args);
          }
        });
  }

  /** The public {@code OnDoneCallback} a delegate's click takes; its defaults do nothing. */
  private Object onDone() throws ClassNotFoundException {
    Class<?> type = load("OnDoneCallback");
    return Proxy.newProxyInstance(
        type.getClassLoader(),
        new Class<?>[] {type},
        (proxy, method, args) -> {
          if (method.getName().equals("onFailure")) {
            System.err.println("car: click failed: " + describeFailure(unwrap(args[0])));
            return null;
          }
          return method.getDeclaringClass() == Object.class ? objectMethod(proxy, method, args) : null;
        });
  }

  // ---------------------------------------------------------------------------------------------
  // Reflection

  private Class<?> load(String simpleName) throws ClassNotFoundException {
    ClassLoader loader = app.getClassLoader();
    return Class.forName(CAR + simpleName, true, loader);
  }

  private Object asInterface(String aidl, IBinder binder) throws ReflectiveOperationException {
    return load(aidl + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
  }

  private Object bundleable(Object value) throws ReflectiveOperationException {
    return load("serialization.Bundleable").getMethod("create", Object.class).invoke(null, value);
  }

  private static Object unwrap(Object bundleable) {
    if (bundleable == null) return null;
    try {
      return bundleable.getClass().getMethod("get").invoke(bundleable);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("car: cannot read a Bundleable", e);
    }
  }

  private static String describeFailure(Object failure) {
    if (failure == null) return "(no response)";
    try {
      Object type = failure.getClass().getMethod("getErrorType").invoke(failure);
      Object stack = failure.getClass().getMethod("getStackTrace").invoke(failure);
      return "error type " + type + "\n" + stack;
    } catch (ReflectiveOperationException e) {
      return String.valueOf(failure);
    }
  }

  /** Calls [name] on [target] with [args], matching by name and arity. */
  private static Object call(Object target, String name, Object... args)
      throws ReflectiveOperationException {
    for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
      for (Class<?> iface : type.getInterfaces()) {
        for (Method method : iface.getMethods()) {
          if (method.getName().equals(name) && method.getParameterCount() == args.length) {
            return method.invoke(target, args);
          }
        }
      }
    }
    for (Method method : target.getClass().getMethods()) {
      if (method.getName().equals(name) && method.getParameterCount() == args.length) {
        return method.invoke(target, args);
      }
    }
    throw new NoSuchMethodException(target.getClass().getName() + "." + name);
  }

  private static Object objectMethod(Object proxy, Method method, Object[] args) {
    switch (method.getName()) {
      case "hashCode":
        return System.identityHashCode(proxy);
      case "equals":
        return proxy == args[0];
      case "toString":
        return "CarAppHost$" + method.getDeclaringClass().getSimpleName();
      default:
        return null;
    }
  }

  static String describe(Throwable e) {
    Throwable cause = e;
    while (cause.getCause() != null
        && (cause instanceof java.lang.reflect.InvocationTargetException
            || cause instanceof RuntimeException && cause.getMessage() == null)) {
      cause = cause.getCause();
    }
    return cause.getClass().getSimpleName() + ": " + cause.getMessage();
  }
}
