package ee.schimke.composeai.simulator.shadows;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Region;
import android.view.Display;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import ee.schimke.composeai.simulator.Displays;
import ee.schimke.composeai.simulator.MainThread;
import ee.schimke.composeai.simulator.SimulatorHooks;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowUiAutomation;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code UiAutomation} shadow, one display at a time and from any thread.
 *
 * <p>Robolectric's own composes every window into one screenshot and gives a touch to the
 * top-most window, whatever display either is on, so an app's {@code Presentation} on a second
 * display would cover the phone's screen and take its touches. Here a screenshot — which is also
 * what Robolectric's window paints — is the default display's alone, and input goes to the display
 * {@link Displays#routeOf} names; {@link Displays} draws and drives the others.
 *
 * <p>Robolectric's window queries ({@code getRootInActiveWindow}, which UiAutomator's {@code
 * UiDevice} reads for every {@code findObject} and {@code wait}) and {@code setRotation} run on
 * the calling thread unless the looper is in instrumentation-test mode; in the simulator's paused
 * mode a test's own thread then reads the activity monitor, which androidx.test refuses off the
 * main thread. Here they run on the main thread ({@link MainThread}), as a device's system server
 * answers them while the app keeps running. Added to the shadow map by name, by {@link
 * SimulatorSandbox}.
 */
@Implements(className = "android.app.UiAutomation")
public class SimulatorShadowUiAutomation extends ShadowUiAutomation {

  @RealObject private UiAutomation realAutomation;

  private static final List<LinkedBlockingQueue<AccessibilityEvent>> EVENT_QUEUES =
      new CopyOnWriteArrayList<>();

  private static final java.util.Map<SimulatorShadowUiAutomation, UiAutomation.OnAccessibilityEventListener>
      LISTENERS = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

  /**
   * Delivers an {@link AccessibilityEvent} (a view's, through {@link
   * SimulatorShadowAccessibilityManager}, or a Toast notification) to active waiters and to the
   * listeners set with {@code setOnAccessibilityEventListener}, each a sealed copy, as a device
   * hands a service events it can read but not change.
   */
  public static void postAccessibilityEvent(AccessibilityEvent event) {
    if (event == null) return;
    for (LinkedBlockingQueue<AccessibilityEvent> queue : EVENT_QUEUES) {
      queue.offer(sealed(event));
    }
    UiAutomation.OnAccessibilityEventListener[] listeners;
    synchronized (LISTENERS) {
      listeners = LISTENERS.values().toArray(new UiAutomation.OnAccessibilityEventListener[0]);
    }
    for (UiAutomation.OnAccessibilityEventListener listener : listeners) {
      listener.onAccessibilityEvent(sealed(event));
    }
  }

  /** Drops the listeners of classes [loader] defined: the process they ran in has ended. */
  public static void forget(ClassLoader loader) {
    synchronized (LISTENERS) {
      LISTENERS.values().removeIf(listener -> listener.getClass().getClassLoader() == loader);
    }
  }

  private static AccessibilityEvent sealed(AccessibilityEvent event) {
    AccessibilityEvent copy = AccessibilityEvent.obtain(event);
    try {
      AccessibilityEvent.class.getMethod("setSealed", boolean.class).invoke(copy, true);
    } catch (ReflectiveOperationException e) {
      // A platform without the hidden setter: the copy stays writable.
    }
    return copy;
  }

  /**
   * One made by a program rather than got from an {@code Instrumentation}: an {@code app_process}
   * server's own. There is no accessibility service to register with, and nothing here asks one.
   */
  @Implementation
  protected void connect(int flags) {
    ReflectionHelpers.setField(realAutomation, "mFlags", flags);
    SimulatorShadowAccessibilityManager.uiAutomationConnected(RuntimeEnvironment.getApplication());
  }

  @Implementation
  protected void connect() {
    connect(0);
  }

  @Implementation(minSdk = 31)
  protected void connectWithTimeout(int flags, long timeoutMillis) {
    connect(flags);
  }

  @Implementation
  protected void disconnect() {
    LISTENERS.remove(this);
  }

  @Implementation
  protected void setOnAccessibilityEventListener(
      UiAutomation.OnAccessibilityEventListener listener) {
    if (listener == null) LISTENERS.remove(this);
    else LISTENERS.put(this, listener);
  }

  @Implementation
  protected AccessibilityEvent executeAndWaitForEvent(
      Runnable command, UiAutomation.AccessibilityEventFilter filter, long timeoutMillis)
      throws TimeoutException {
    LinkedBlockingQueue<AccessibilityEvent> queue = new LinkedBlockingQueue<>();
    EVENT_QUEUES.add(queue);
    try {
      if (command != null) command.run();
      long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
      while (true) {
        long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 0) {
          throw new TimeoutException(
              "Expected event not received within: " + timeoutMillis + " ms");
        }
        AccessibilityEvent event;
        try {
          event = queue.poll(Math.min(remainingMs, 50L), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new TimeoutException("Interrupted while waiting for accessibility event");
        }
        if (event != null && (filter == null || filter.accept(event))) {
          return event;
        }
      }
    } finally {
      EVENT_QUEUES.remove(queue);
    }
  }

  @Implementation
  @Override
  protected Bitmap takeScreenshot() throws Exception {
    return Displays.capture(Display.DEFAULT_DISPLAY);
  }

  @Implementation
  @Override
  protected boolean injectInputEvent(InputEvent event, boolean sync) {
    int display = Displays.routeOf(event);
    if (event instanceof KeyEvent key
        && MainThread.get(() -> SimulatorHooks.systemKey(key, display))) {
      return true;
    }
    return Displays.inject(event, display);
  }

  /**
   * The hidden form tools reach by reflection to inject without waiting for window animations.
   * There is no such wait here, so it is the same as the public one.
   */
  @Implementation
  protected boolean injectInputEvent(InputEvent event, boolean sync, boolean waitForAnimations) {
    return injectInputEvent(event, sync);
  }

  /** Returns once the main thread has handled what was injected before it. */
  @Implementation
  protected void syncInputTransactions() {
    MainThread.get(() -> null);
  }

  /**
   * A shell command from the test, as {@code adb shell} would run it, its output in the descriptor
   * returned. {@code am wait-for-broadcast-idle} (with any {@code --flush-broadcast-loopers}, and a
   * leading {@code timeout <duration>}) waits for the main thread to have delivered what was sent
   * before it, where the simulator delivers every broadcast, and prints what the activity manager
   * prints. Anything else runs through the simulator's adb shell translation ({@code shell}
   * command), its result written as JSON.
   */
  @Implementation
  protected android.os.ParcelFileDescriptor executeShellCommand(String command) {
    String line = command.trim().replaceFirst("^timeout\\s+\\S+\\s+", "");
    String output;
    if (line.startsWith("am wait-for-broadcast-idle")) {
      // Twice: a broadcast's receiver may send another, which the first pass queued behind it.
      MainThread.get(() -> null);
      MainThread.get(() -> null);
      output = "All broadcast queues are idle!\n";
    } else {
      output = MainThread.get(() -> SimulatorHooks.shell(line));
    }
    try {
      java.io.File file = java.io.File.createTempFile("shell", ".out");
      file.deleteOnExit();
      java.nio.file.Files.writeString(file.toPath(), output);
      return android.os.ParcelFileDescriptor.open(
          file, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @Implementation
  @Override
  protected boolean setRotation(int rotation) {
    return MainThread.get(() -> super.setRotation(rotation));
  }

  @Implementation
  protected AccessibilityNodeInfo getRootInActiveWindow() {
    return MainThread.get(() -> activeRoot(() -> superCall("getRootInActiveWindow")));
  }

  @Implementation
  protected AccessibilityNodeInfo getRootInActiveWindow(int prefetchingStrategy) {
    return MainThread.get(
        () ->
            activeRoot(() -> superCall("getRootInActiveWindow", int.class, prefetchingStrategy)));
  }

  /**
   * The node of {@link Displays#activeWindow}'s view, read in-process as Robolectric's own is
   * ({@code AccessibilityNodeInfo(View)}, then {@code setQueryFromAppProcessEnabled}): the window
   * in front in the simulator's back stack, so a home screen brought forward (a widget pin sheet)
   * or a dialog over the app is what UiAutomator searches. [fallback] when there is none, or this
   * platform lacks those hidden methods.
   */
  private static AccessibilityNodeInfo activeRoot(
      java.util.concurrent.Callable<Object> fallback) throws Exception {
    AccessibilityNodeInfo node = nodeOf(Displays.activeWindow(Display.DEFAULT_DISPLAY));
    return node != null ? node : (AccessibilityNodeInfo) fallback.call();
  }

  /** [view]'s node, read in-process; null below API 34, which has no in-process query. */
  static AccessibilityNodeInfo nodeOf(android.view.View view) {
    if (view == null || !view.isAttachedToWindow()) return null;
    SimulatorShadowAccessibilityManager.identify(view);
    try {
      AccessibilityNodeInfo node =
          AccessibilityNodeInfo.class
              .getDeclaredConstructor(android.view.View.class)
              .newInstance(view);
      AccessibilityNodeInfo.class
          .getMethod("setQueryFromAppProcessEnabled", android.view.View.class, boolean.class)
          .invoke(node, view, true);
      node.refresh();
      return node;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  /**
   * What the system server gives a new {@code UiAutomation} connection ({@code
   * UiAutomationManager}), until {@code setServiceInfo} changes it; Robolectric's has none, and
   * answers null, which no device does.
   */
  private AccessibilityServiceInfo serviceInfo;

  @Implementation
  protected synchronized AccessibilityServiceInfo getServiceInfo() {
    if (serviceInfo == null) {
      serviceInfo = new AccessibilityServiceInfo();
      serviceInfo.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
      serviceInfo.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
      serviceInfo.flags =
          AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
              | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
    }
    return serviceInfo;
  }

  @Implementation
  protected synchronized void setServiceInfo(AccessibilityServiceInfo info) {
    serviceInfo = info;
  }

  /**
   * The windows on the screen, top-most first ({@link Displays#accessibilityWindows}), each with
   * its root node: with {@code FLAG_RETRIEVE_INTERACTIVE_WINDOWS} set, as on a device, and none
   * below API 34, where {@code getRootInActiveWindow} is all there is.
   */
  @Implementation
  protected List<AccessibilityWindowInfo> getWindows() {
    if ((getServiceInfo().flags & AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS)
        == 0) {
      return new java.util.ArrayList<>();
    }
    return MainThread.get(
        () -> {
          List<AccessibilityWindowInfo> infos = new java.util.ArrayList<>();
          List<Displays.AccessibleWindow> windows =
              Displays.accessibilityWindows(Display.DEFAULT_DISPLAY);
          for (int i = 0; i < windows.size(); i++) {
            Displays.AccessibleWindow window = windows.get(i);
            AccessibilityNodeInfo root = nodeOf(window.view());
            if (root == null) continue;
            AccessibilityWindowInfo info = AccessibilityWindowInfo.obtain();
            set(info, "setId", int.class, root.getWindowId());
            set(info, "setType", int.class, windowType(window.type()));
            set(info, "setLayer", int.class, windows.size() - 1 - i);
            set(info, "setRegionInScreen", Region.class, new Region(window.bounds()));
            set(info, "setActive", boolean.class, window.active());
            set(info, "setFocused", boolean.class, window.active());
            set(info, "setTitle", CharSequence.class, window.title());
            SimulatorShadowAccessibilityWindowInfo.setView(info, window.view());
            infos.add(info);
          }
          return infos;
        });
  }

  private static <T> void set(
      AccessibilityWindowInfo info, String setter, Class<T> type, T value) {
    ReflectionHelpers.callInstanceMethod(info, setter, ClassParameter.from(type, value));
  }

  /** The {@code AccessibilityWindowInfo} type of a {@code WindowManager.LayoutParams} one. */
  private static int windowType(int type) {
    if (type == WindowManager.LayoutParams.TYPE_INPUT_METHOD
        || type == WindowManager.LayoutParams.TYPE_INPUT_METHOD_DIALOG) {
      return AccessibilityWindowInfo.TYPE_INPUT_METHOD;
    }
    if (type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
      return AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY;
    }
    return type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW
        ? AccessibilityWindowInfo.TYPE_APPLICATION
        : AccessibilityWindowInfo.TYPE_SYSTEM;
  }

  /**
   * Waits for the screen to settle, as a device's {@code UiAutomation} waits for its accessibility
   * events to go quiet: UiAutomator calls it before every search, so a node it finds is not still
   * sliding into place (a bottom sheet's items, tapped mid-animation, were missed). The simulator
   * has no accessibility events; a window drawing a frame stands in for one. Quiet means no window
   * on the display drew for [idleTimeoutMillis], at most {@value #QUIET_MILLIS} ms; the wait gives
   * up, without the {@code TimeoutException} a device would throw and UiAutomator ignores, after
   * {@value #SETTLE_MILLIS} ms at most, so a spinner or a blinking cursor costs a bounded wait.
   */
  @Implementation
  protected void waitForIdle(long idleTimeoutMillis, long globalTimeoutMillis) {
    if (MainThread.isCurrent()) return;
    long quiet = Math.min(idleTimeoutMillis, QUIET_MILLIS) * 1_000_000L;
    long deadline = System.nanoTime() + Math.min(globalTimeoutMillis, SETTLE_MILLIS) * 1_000_000L;
    while (System.nanoTime() < deadline) {
      long lastDraw = MainThread.get(Draws::watch);
      if (System.nanoTime() - lastDraw >= quiet) return;
      try {
        Thread.sleep(16);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private static final long QUIET_MILLIS = 150;
  private static final long SETTLE_MILLIS = 1_500;

  /** When a window on the default display last drew, by {@code System.nanoTime()}. */
  private static final class Draws {
    private static volatile long last = System.nanoTime();
    private static final java.util.Set<android.view.ViewTreeObserver> watched =
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    /** Watches the windows showing now (on the main thread), and says when one last drew. */
    static long watch() {
      for (android.view.View window : Displays.windows(Display.DEFAULT_DISPLAY)) {
        android.view.ViewTreeObserver observer = window.getViewTreeObserver();
        if (observer.isAlive() && watched.add(observer)) {
          observer.addOnDrawListener(() -> last = System.nanoTime());
          // A window that just appeared is a change in itself.
          last = System.nanoTime();
        }
      }
      return last;
    }
  }

  /**
   * Robolectric's own [name], called as {@code super} would: it has these window queries from
   * 4.18, newer than the shadows this class compiles against, so they are found at run time. Null
   * when this Robolectric lacks it, as the framework's answer is without an accessibility service.
   */
  private Object superCall(String name, Object... typesThenArgs) throws Exception {
    int half = typesThenArgs.length / 2;
    Class<?>[] types = new Class<?>[half];
    Object[] args = new Object[half];
    for (int i = 0; i < half; i++) {
      types[i] = (Class<?>) typesThenArgs[i];
      args[i] = typesThenArgs[half + i];
    }
    MethodHandle method;
    try {
      method =
          MethodHandles.lookup()
              .findSpecial(
                  ShadowUiAutomation.class,
                  name,
                  MethodType.methodType(AccessibilityNodeInfo.class, types),
                  SimulatorShadowUiAutomation.class);
    } catch (NoSuchMethodException e) {
      return null;
    }
    Object[] all = new Object[half + 1];
    all[0] = this;
    System.arraycopy(args, 0, all, 1, half);
    try {
      return method.invokeWithArguments(all);
    } catch (Exception | Error e) {
      throw e;
    } catch (Throwable t) {
      throw new RuntimeException(t);
    }
  }
}
