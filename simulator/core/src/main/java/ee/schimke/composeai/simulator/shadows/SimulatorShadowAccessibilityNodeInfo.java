package ee.schimke.composeai.simulator.shadows;

import android.view.accessibility.AccessibilityNodeInfo;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code AccessibilityNodeInfo} shadow, reading a node's child or parent without
 * prefetching. A strategy only says what a service fetches ahead into its cache, to save calls
 * between processes; read in-process there is no cache, and with {@code
 * FLAG_PREFETCH_UNINTERRUPTIBLE} the framework answered null for a child that is there. Added to
 * the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.view.accessibility.AccessibilityNodeInfo")
public class SimulatorShadowAccessibilityNodeInfo extends ShadowAccessibilityNodeInfo {

  private static final int NO_PREFETCH = 0;

  @RealObject private AccessibilityNodeInfo node;

  @Implementation(minSdk = 33)
  protected AccessibilityNodeInfo getChild(int index, int prefetchingStrategy) {
    return Shadow.directlyOn(
        node,
        AccessibilityNodeInfo.class,
        "getChild",
        ClassParameter.from(int.class, index),
        ClassParameter.from(int.class, NO_PREFETCH));
  }

  @Implementation(minSdk = 33)
  protected AccessibilityNodeInfo getParent(int prefetchingStrategy) {
    return Shadow.directlyOn(
        node,
        AccessibilityNodeInfo.class,
        "getParent",
        ClassParameter.from(int.class, NO_PREFETCH));
  }
}
