package ee.schimke.composeai.simulator.shadows;

import android.view.WindowInsets;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;

/**
 * {@code WindowInsets} whose suppressed-scrim types include the navigation bar under gesture
 * navigation, as a device's window manager marks its insets source ({@code
 * InsetsSource.FLAG_SUPPRESS_SCRIM}, from {@code config_navBarNeedsScrim}). Robolectric's {@code
 * SystemUi} never sets that flag, so a window with a transparent navigation bar (edge to edge, as
 * API 35 enforces) drew the contrast scrim a three-button bar gets: a grey band along the bottom
 * of every full-screen capture, where an emulator's is clear. Added to the shadow map by {@code
 * SimulatorSandbox}; {@code NavigationBar} says which navigation the simulator shows.
 */
@Implements(value = WindowInsets.class, minSdk = 34)
public class SimulatorShadowWindowInsets {

  private static volatile boolean gestureNavigation;

  /** Whether the default display shows gesture navigation, set as its mode changes. */
  public static void setGestureNavigation(boolean gesture) {
    gestureNavigation = gesture;
  }

  @RealObject private WindowInsets insets;

  @Implementation(minSdk = 34)
  protected int getSuppressScrimTypes() {
    int types = Shadow.directlyOn(insets, WindowInsets.class, "getSuppressScrimTypes");
    return gestureNavigation ? types | WindowInsets.Type.navigationBars() : types;
  }
}
