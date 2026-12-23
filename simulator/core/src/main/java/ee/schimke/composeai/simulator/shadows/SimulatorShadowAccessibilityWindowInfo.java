package ee.schimke.composeai.simulator.shadows;

import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import ee.schimke.composeai.simulator.MainThread;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAccessibilityWindowInfo;

/**
 * Robolectric's {@code AccessibilityWindowInfo} shadow, for a window {@code
 * UiAutomation.getWindows} lists ({@link SimulatorShadowUiAutomation}): its root is read from the
 * window's view each time it is asked for, as the accessibility manager reads it on a device.
 * Robolectric's own takes a root a test sets, and refuses one read in-process. Added to the shadow
 * map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.view.accessibility.AccessibilityWindowInfo")
public class SimulatorShadowAccessibilityWindowInfo extends ShadowAccessibilityWindowInfo {

  private View view;

  /** Makes [info] the window whose root view is [view]. */
  static void setView(AccessibilityWindowInfo info, View view) {
    SimulatorShadowAccessibilityWindowInfo shadow = Shadow.extract(info);
    shadow.view = view;
  }

  @Implementation
  protected static AccessibilityWindowInfo obtain(AccessibilityWindowInfo info) {
    AccessibilityWindowInfo copy = ShadowAccessibilityWindowInfo.obtain(info);
    SimulatorShadowAccessibilityWindowInfo from = Shadow.extract(info);
    setView(copy, from.view);
    return copy;
  }

  @Implementation
  @Override
  protected AccessibilityNodeInfo getRoot() {
    return view == null
        ? super.getRoot()
        : MainThread.get(() -> SimulatorShadowUiAutomation.nodeOf(view));
  }

  /** What is fetched ahead changes only how fast a device answers, not what. */
  @Implementation(minSdk = 33)
  protected AccessibilityNodeInfo getRoot(int prefetchingStrategy) {
    return getRoot();
  }
}
