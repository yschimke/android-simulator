package ee.schimke.composeai.simulator;

import android.content.Intent;
import java.util.TimeZone;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Lightweight extension hooks allowing form-factor modules ({@code :simulator-wear}, {@code
 * :simulator-mobile}, {@code :simulator-wearable}) to plug into {@code :simulator-core} without
 * circular module dependencies.
 */
public final class SimulatorHooks {

  /** System property that enables the Wear or phone launcher shell. */
  public static final String LAUNCHER_PROPERTY = "composeai.simulator.launcher";

  /** Battery/display/timezone observer implemented by Wear's {@code WatchState}. */
  public interface WatchStateObserver {
    void syncBattery(int percent, boolean charging, boolean low, boolean powerSave);

    void syncDisplay(boolean ambient, boolean burnIn, boolean lowBit);

    void notifyTimezoneChanged();
  }

  /** Wear system UI screen power listener implemented by {@code WearSystemUi}. */
  public interface WearScreenListener {
    void screen(ScreenPolicy.State state);
  }

  /** Phone lock screen hook implemented by {@code LockScreen}. */
  public interface LockScreenHost {
    void screenOff();

    boolean hold(Navigator.Entry sleeping);
  }

  /**
   * Full Space XR spatial compositor, pointer router, and hierarchy projection hook implemented by
   * {@code :simulator-xr}. When active on a display, {@link Displays#capture} delegates compositing,
   * pointer input routes through inverse perspective projection, and {@link Hierarchy} projects
   * spatial panel bounds onto the composed frame.
   */
  public interface SpatialDisplayHook {
    /** Whether Full Space spatial compositing is currently active on display {@code displayId}. */
    boolean isActive(int displayId);

    /** Renders display {@code displayId}'s spatial scene into a {@code widthPx}×{@code heightPx} bitmap. */
    android.graphics.Bitmap capture(int displayId, int widthPx, int heightPx);

    /** Routes a display-space pointer {@link android.view.MotionEvent} to the hit spatial panel. */
    boolean inject(android.view.MotionEvent event, int displayId);

    /** Whether {@code root} is the activity's main window while hidden in Full Space. */
    boolean isHiddenMainRoot(android.view.View root);

    /** Whether {@code root} is a managed spatial panel root whose bounds need 3D-to-2D projection. */
    boolean isSpatialPanelRoot(android.view.View root);

    /**
     * Refreshes cached spatial panel projections at the start of a {@link Hierarchy} traversal on
     * display {@code displayId} so bounds always reflect the latest camera, poses, and visibility.
     */
    default void beginHierarchy(int displayId) {}

    /**
     * Projects {@code rect} from {@code root}'s window coordinates into the composed display's
     * pixel coordinates. Returns {@code false} if the panel is hidden or outside the viewport.
     */
    boolean mapSpatialRootRect(android.view.View root, android.graphics.Rect rect);
  }

  private static final java.util.List<UnaryOperator<Intent>> bindIntentCanonicalizers =
      new java.util.concurrent.CopyOnWriteArrayList<>();
  private static final java.util.List<Predicate<Intent>> broadcastInterceptors =
      new java.util.concurrent.CopyOnWriteArrayList<>();
  private static final java.util.List<
          java.util.function.Function<Intent, android.content.ComponentName>>
      startServiceInterceptors = new java.util.concurrent.CopyOnWriteArrayList<>();
  private static volatile LongSupplier clockSource;
  private static volatile WatchStateObserver watchStateObserver;
  private static volatile java.util.function.Consumer<android.location.Location> locationObserver;
  private static final java.util.List<java.util.function.Consumer<android.location.Location>>
      locationObservers = new java.util.concurrent.CopyOnWriteArrayList<>();

  private SimulatorHooks() {}

  public static void setLocationObserver(
      java.util.function.Consumer<android.location.Location> observer) {
    locationObserver = observer;
  }

  public static void addLocationObserver(
      java.util.function.Consumer<android.location.Location> observer) {
    if (observer != null && !locationObservers.contains(observer)) {
      locationObservers.add(observer);
    }
  }

  public static void removeLocationObserver(
      java.util.function.Consumer<android.location.Location> observer) {
    if (observer != null) locationObservers.remove(observer);
  }

  public static void notifyLocation(android.location.Location location) {
    if (location == null) return;
    java.util.function.Consumer<android.location.Location> obs = locationObserver;
    if (obs != null) obs.accept(location);
    for (java.util.function.Consumer<android.location.Location> listener : locationObservers) {
      listener.accept(location);
    }
  }

  public static void setBindIntentCanonicalizer(UnaryOperator<Intent> canonicalizer) {
    if (canonicalizer != null && !bindIntentCanonicalizers.contains(canonicalizer)) {
      bindIntentCanonicalizers.add(canonicalizer);
    }
  }

  public static void addBindIntentCanonicalizer(UnaryOperator<Intent> canonicalizer) {
    if (canonicalizer != null) bindIntentCanonicalizers.add(canonicalizer);
  }

  public static Intent canonicalBindIntent(Intent intent) {
    Intent current = intent;
    for (UnaryOperator<Intent> fn : bindIntentCanonicalizers) {
      Intent next = fn.apply(current);
      if (next != null) current = next;
    }
    return current;
  }

  public static void setBroadcastInterceptor(Predicate<Intent> interceptor) {
    if (interceptor != null && !broadcastInterceptors.contains(interceptor)) {
      broadcastInterceptors.add(interceptor);
    }
  }

  public static void addBroadcastInterceptor(Predicate<Intent> interceptor) {
    if (interceptor != null) broadcastInterceptors.add(interceptor);
  }

  public static boolean interceptBroadcast(Intent intent) {
    for (Predicate<Intent> fn : broadcastInterceptors) {
      if (fn.test(intent)) return true;
    }
    return false;
  }

  public static void addStartServiceInterceptor(
      java.util.function.Function<Intent, android.content.ComponentName> interceptor) {
    if (interceptor != null) startServiceInterceptors.add(interceptor);
  }

  public static android.content.ComponentName interceptStartService(Intent intent) {
    for (java.util.function.Function<Intent, android.content.ComponentName> fn :
        startServiceInterceptors) {
      android.content.ComponentName handled = fn.apply(intent);
      if (handled != null) return handled;
    }
    return null;
  }

  public static void setClockSource(LongSupplier source) {
    clockSource = source;
  }

  public static long currentTimeMillis() {
    LongSupplier source = clockSource;
    return source != null ? source.getAsLong() : System.currentTimeMillis();
  }

  public static void setWatchStateObserver(WatchStateObserver observer) {
    watchStateObserver = observer;
  }

  public static void syncBattery(int percent, boolean charging, boolean low, boolean powerSave) {
    WatchStateObserver obs = watchStateObserver;
    if (obs != null) obs.syncBattery(percent, charging, low, powerSave);
  }

  public static void syncDisplay(boolean ambient, boolean burnIn, boolean lowBit) {
    WatchStateObserver obs = watchStateObserver;
    if (obs != null) obs.syncDisplay(ambient, burnIn, lowBit);
  }

  public static void notifyTimezoneChanged() {
    WatchStateObserver obs = watchStateObserver;
    if (obs != null) obs.notifyTimezoneChanged();
  }

  /** System-level key handler implemented by {@code Session}. */
  public interface SystemKeyHandler {
    boolean onSystemKey(android.view.KeyEvent event, int displayId);
  }

  private static volatile SystemKeyHandler systemKeyHandler;
  private static volatile SystemKeyHandler wearKeyInterceptor;
  private static volatile Runnable cycleNowHandler;
  private static volatile java.util.function.BiConsumer<Integer, String> touchpadHandler;
  private static volatile java.util.function.Function<String, String> shellHandler;
  private static final java.lang.reflect.Method ALLOC_METHOD = findAllocMethod();

  public static void setSystemKeyHandler(SystemKeyHandler handler) {
    systemKeyHandler = handler;
  }

  public static boolean systemKey(android.view.KeyEvent event, int displayId) {
    SystemKeyHandler h = systemKeyHandler;
    return h != null && h.onSystemKey(event, displayId);
  }

  public static void setWearKeyInterceptor(SystemKeyHandler interceptor) {
    wearKeyInterceptor = interceptor;
  }

  public static boolean wearInterceptsKey(android.view.KeyEvent event, int displayId) {
    SystemKeyHandler h = wearKeyInterceptor;
    return h != null && h.onSystemKey(event, displayId);
  }

  /** Plays a touchpad gesture on a display, as the {@code touchpad} command does; by Session. */
  public static void setTouchpadHandler(java.util.function.BiConsumer<Integer, String> handler) {
    touchpadHandler = handler;
  }

  /** The glasses touchpad's [gesture] on display [displayId], on the main thread. */
  public static void touchpad(int displayId, String gesture) {
    java.util.function.BiConsumer<Integer, String> h = touchpadHandler;
    if (h != null) h.accept(displayId, gesture);
  }

  public static void setCycleNowHandler(Runnable handler) {
    cycleNowHandler = handler;
  }

  public static void cycleNow() {
    Runnable r = cycleNowHandler;
    if (r != null) r.run();
  }

  public static void setShellHandler(java.util.function.Function<String, String> handler) {
    shellHandler = handler;
  }

  public static String shell(String commandLine) {
    java.util.function.Function<String, String> h = shellHandler;
    return h != null ? h.apply(commandLine) : "";
  }

  private static volatile java.util.function.Function<String, String> commandHandler;

  /** Runs a control-channel command for a test in the simulator's process; by Session. */
  public static void setCommandHandler(java.util.function.Function<String, String> handler) {
    commandHandler = handler;
  }

  /**
   * A control-channel command ({@code {"cmd":"usb","op":"attach",…}}, as one line of {@code
   * --control}) run on the main thread for code in the simulator's own process: an instrumentation
   * test's {@code SimulatorDevice} rule ({@code :simulator-device}), which calls this by
   * reflection. Its answer is {@code {"ok":true,"result":{…}}} or {@code
   * {"ok":false,"error":"…"}}, as JSON text, so nothing but strings crosses between the test's
   * classes and the simulator's. From any thread; a command from the main thread runs at once.
   */
  public static String command(String json) {
    java.util.function.Function<String, String> h = commandHandler;
    if (h == null) {
      return "{\"ok\":false,\"error\":\"no simulator session to run the command\"}";
    }
    return MainThread.get(() -> h.apply(json));
  }

  private static java.lang.reflect.Method findAllocMethod() {
    try {
      Class<?> cls = Class.forName("com.sun.management.ThreadMXBean");
      return cls.getMethod("getCurrentThreadAllocatedBytes");
    } catch (Throwable ignored) {
      return null;
    }
  }

  public static long currentThreadAllocatedBytes() {
    java.lang.reflect.Method m = ALLOC_METHOD;
    if (m == null) return -1L;
    try {
      Object bean = java.lang.management.ManagementFactory.getThreadMXBean();
      if (!m.getDeclaringClass().isInstance(bean)) return -1L;
      Object result = m.invoke(bean);
      return result instanceof Long ? ((Long) result).longValue() : -1L;
    } catch (Throwable ignored) {
      return -1L;
    }
  }

  public static void simId(android.view.View view, String name) {
    view.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    view.setAccessibilityDelegate(
        new android.view.View.AccessibilityDelegate() {
          @Override
          public void onInitializeAccessibilityNodeInfo(
              android.view.View host, android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(host, info);
            info.setViewIdResourceName("sim:id/" + name);
          }
        });
  }

  /** Listener invoked when {@code --privacy-canaries} seeds account email, name and Advertising ID. */
  public interface PrivacyCanaryListener {
    void onPrivacyCanaries(String email, String displayName, String advertisingId);
  }

  private static final java.util.List<PrivacyCanaryListener> privacyCanaryListeners =
      new java.util.concurrent.CopyOnWriteArrayList<>();
  private static volatile String lastCanaryEmail;
  private static volatile String lastCanaryName;
  private static volatile String lastCanaryAdId;

  public static void addPrivacyCanaryListener(PrivacyCanaryListener listener) {
    if (listener == null) return;
    if (!privacyCanaryListeners.contains(listener)) {
      privacyCanaryListeners.add(listener);
    }
    if (lastCanaryEmail != null || lastCanaryAdId != null) {
      listener.onPrivacyCanaries(lastCanaryEmail, lastCanaryName, lastCanaryAdId);
    }
  }

  public static void notifyPrivacyCanaries(
      String email, String displayName, String advertisingId) {
    lastCanaryEmail = email;
    lastCanaryName = displayName;
    lastCanaryAdId = advertisingId;
    for (PrivacyCanaryListener listener : privacyCanaryListeners) {
      listener.onPrivacyCanaries(email, displayName, advertisingId);
    }
  }

  private static volatile SpatialDisplayHook spatialDisplayHook;

  public static void setSpatialDisplayHook(SpatialDisplayHook hook) {
    spatialDisplayHook = hook;
  }

  public static boolean spatialDisplayActive(int displayId) {
    SpatialDisplayHook h = spatialDisplayHook;
    return h != null && h.isActive(displayId);
  }

  public static android.graphics.Bitmap spatialCapture(int displayId, int widthPx, int heightPx) {
    SpatialDisplayHook h = spatialDisplayHook;
    return h != null ? h.capture(displayId, widthPx, heightPx) : null;
  }

  public static boolean spatialInject(android.view.MotionEvent event, int displayId) {
    SpatialDisplayHook h = spatialDisplayHook;
    return h != null && h.inject(event, displayId);
  }

  public static boolean isSpatialHiddenMainRoot(android.view.View root) {
    SpatialDisplayHook h = spatialDisplayHook;
    return h != null && h.isHiddenMainRoot(root);
  }

  public static boolean isSpatialPanelRoot(android.view.View root) {
    SpatialDisplayHook h = spatialDisplayHook;
    return h != null && h.isSpatialPanelRoot(root);
  }

  public static void beginSpatialHierarchy(int displayId) {
    SpatialDisplayHook h = spatialDisplayHook;
    if (h != null) h.beginHierarchy(displayId);
  }

  public static boolean mapSpatialRootRect(android.view.View root, android.graphics.Rect rect) {
    SpatialDisplayHook h = spatialDisplayHook;
    return h == null || h.mapSpatialRootRect(root, rect);
  }

  public static TimeZone parseTimezone(String id) {
    TimeZone zone = TimeZone.getTimeZone(id);
    if (!zone.getID().equals(id) && !"GMT".equals(id) && !"UTC".equals(id)) {
      throw new IllegalArgumentException("unknown time zone " + id);
    }
    return zone;
  }
}
