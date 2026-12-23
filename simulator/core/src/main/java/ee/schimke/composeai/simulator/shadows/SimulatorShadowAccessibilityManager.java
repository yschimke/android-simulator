package ee.schimke.composeai.simulator.shadows;

import android.graphics.Matrix;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import ee.schimke.composeai.simulator.MainThread;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAccessibilityManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * Robolectric's {@code AccessibilityManager} shadow, turned on as a device's is once a test
 * connects {@code UiAutomation}: the system server counts that connection as an accessibility
 * service, so {@link AccessibilityManager#isEnabled()} reads true in every app and views send
 * their {@link AccessibilityEvent}s (clicks, focus, scrolls, window and content changes). Those
 * events go to {@link SimulatorShadowUiAutomation}, where {@code executeAndWaitForEvent} and the
 * listener UiAutomator registers receive them: {@code clickAndWait(Until.newWindow())} and {@code
 * scroll}/{@code fling}, which wait for {@code TYPE_WINDOW_STATE_CHANGED} and {@code
 * TYPE_VIEW_SCROLLED}, then return as on a device instead of timing out.
 *
 * <p>Touch exploration stays off, as it does on a device without TalkBack. Robolectric's own
 * shadow keeps every event sent in a list a unit test reads back; here they are only delivered,
 * since a simulator sends them for as long as it runs. Added to the shadow map by name, by {@link
 * SimulatorSandbox}.
 */
@Implements(className = "android.view.accessibility.AccessibilityManager")
public class SimulatorShadowAccessibilityManager extends ShadowAccessibilityManager {

  private static volatile boolean connected;
  private static volatile boolean screenReaderEnabled;
  private static volatile java.util.function.Consumer<AccessibilityEvent> eventListener;

  /**
   * A test connected {@code UiAutomation} ({@code Instrumentation.getUiAutomation}, which {@code
   * UiDevice.getInstance} calls): accessibility is on from now on, and the listeners apps
   * registered (Compose's among them) hear of it, on the main thread as the framework tells them.
   */
  public static void uiAutomationConnected(android.content.Context context) {
    if (connected) return;
    connected = true;
    MainThread.get(
        () -> {
          AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
          ShadowAccessibilityManager shadow = Shadow.extract(manager);
          shadow.setEnabled(true);
          return null;
        });
  }

  /**
   * Turns the simulated screen reader on or off: enables accessibility and touch exploration so
   * views and Compose expose full semantics and emit announcements, as TalkBack does on a device.
   */
  public static void setScreenReaderEnabled(android.content.Context context, boolean enabled) {
    screenReaderEnabled = enabled;
    MainThread.get(
        () -> {
          AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
          ShadowAccessibilityManager shadow = Shadow.extract(manager);
          shadow.setEnabled(enabled || connected);
          shadow.setTouchExplorationEnabled(enabled);
          return null;
        });
  }

  public static boolean isScreenReaderEnabled() {
    return screenReaderEnabled;
  }

  /** Installs or clears the simulated screen reader's listener for {@link AccessibilityEvent}s. */
  public static void setEventListener(java.util.function.Consumer<AccessibilityEvent> listener) {
    eventListener = listener;
  }

  /** The windows given an id by {@link #identify}, by that id. */
  private static final Map<Integer, WeakReference<View>> WINDOWS = new ConcurrentHashMap<>();

  private static int nextWindowId = 1;

  /**
   * Gives [root]'s window an accessibility id of its own, which its nodes then carry: the system
   * server's work, and without it every window here has id 0. On the main thread.
   */
  static void identify(View root) {
    Object attachInfo = ReflectionHelpers.getField(root, "mAttachInfo");
    if (attachInfo == null) return;
    int id = ReflectionHelpers.getField(attachInfo, "mAccessibilityWindowId");
    if (id > 0) return;
    WINDOWS.values().removeIf(window -> window.get() == null);
    ReflectionHelpers.setField(attachInfo, "mAccessibilityWindowId", nextWindowId);
    WINDOWS.put(nextWindowId++, new WeakReference<>(root));
  }

  /**
   * Where window [windowId] is on the screen, which the framework applies to the bounds of the
   * nodes read from it in-process. Robolectric's answer places every window at the origin, so a
   * menu's or a dialog's nodes had bounds relative to it and a tap on one landed elsewhere.
   */
  @Implementation(minSdk = 34)
  protected @ClassName("android.view.accessibility.IAccessibilityManager$WindowTransformationSpec")
      Object getWindowTransformationSpec(int windowId) {
    Matrix matrix = new Matrix();
    WeakReference<View> window = WINDOWS.get(windowId);
    View root = window == null ? null : window.get();
    Object attachInfo = root == null ? null : ReflectionHelpers.getField(root, "mAttachInfo");
    if (attachInfo != null) {
      int left = ReflectionHelpers.getField(attachInfo, "mWindowLeft");
      int top = ReflectionHelpers.getField(attachInfo, "mWindowTop");
      matrix.setTranslate(left, top);
    }
    float[] values = new float[9];
    matrix.getValues(values);
    Object spec =
        ReflectionHelpers.newInstance(
            ReflectionHelpers.loadClass(
                AccessibilityManager.class.getClassLoader(),
                "android.view.accessibility.IAccessibilityManager$WindowTransformationSpec"));
    ReflectionHelpers.setField(spec, "transformationMatrix", values);
    return spec;
  }

  @Implementation
  @Override
  protected void sendAccessibilityEvent(AccessibilityEvent event) {
    if (event.getEventTime() == 0) event.setEventTime(android.os.SystemClock.uptimeMillis());
    java.util.function.Consumer<AccessibilityEvent> listener = eventListener;
    if (listener != null) listener.accept(event);
    SimulatorShadowUiAutomation.postAccessibilityEvent(event);
  }
}
