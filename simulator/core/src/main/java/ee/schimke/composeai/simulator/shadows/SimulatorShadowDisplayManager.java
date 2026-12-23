package ee.schimke.composeai.simulator.shadows;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.view.Display;
import android.view.Surface;
import ee.schimke.composeai.simulator.DisplayMirrors;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code DisplayManager} shadow, with the platform's hidden way to show one display on
 * a surface ({@link DisplayMirrors}): Robolectric's makes a new, empty display. Added to the shadow
 * map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.hardware.display.DisplayManager")
public class SimulatorShadowDisplayManager extends ShadowDisplayManager {

  @Implementation(minSdk = 34)
  protected static VirtualDisplay createVirtualDisplay(
      String name, int width, int height, int displayIdToMirror, Surface surface) {
    Display mirrored =
        RuntimeEnvironment.getApplication()
            .getSystemService(DisplayManager.class)
            .getDisplay(displayIdToMirror);
    if (mirrored == null) throw new IllegalArgumentException("no display " + displayIdToMirror);
    try {
      Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
      Class<?> callback = Class.forName("android.hardware.display.IVirtualDisplayCallback");
      VirtualDisplay virtual =
          ReflectionHelpers.callConstructor(
              VirtualDisplay.class,
              from(global, null),
              from(Display.class, mirrored),
              from(callback, ReflectionHelpers.createNullProxy(callback)),
              from(Surface.class, surface));
      DisplayMirrors.add(virtual, displayIdToMirror, surface);
      return virtual;
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static ClassParameter<?> from(Class<?> type, Object value) {
    return ClassParameter.from((Class) type, value);
  }
}
