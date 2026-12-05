package ee.schimke.composeai.simulator.shadows;

import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import ee.schimke.composeai.simulator.MainThread;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAccessibilityManager;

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

  @Implementation
  @Override
  protected void sendAccessibilityEvent(AccessibilityEvent event) {
    if (event.getEventTime() == 0) event.setEventTime(android.os.SystemClock.uptimeMillis());
    java.util.function.Consumer<AccessibilityEvent> listener = eventListener;
    if (listener != null) listener.accept(event);
    SimulatorShadowUiAutomation.postAccessibilityEvent(event);
  }
}
