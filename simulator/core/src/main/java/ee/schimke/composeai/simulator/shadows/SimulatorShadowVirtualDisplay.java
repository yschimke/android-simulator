package ee.schimke.composeai.simulator.shadows;

import android.hardware.display.VirtualDisplay;
import android.view.Surface;
import ee.schimke.composeai.simulator.DisplayMirrors;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * {@code VirtualDisplay} for one that shows another display ({@link DisplayMirrors}), which the
 * display manager does not know; any other is the platform's. Added to the shadow map by name, by
 * {@link SimulatorSandbox}.
 */
@Implements(className = "android.hardware.display.VirtualDisplay")
public class SimulatorShadowVirtualDisplay {

  @RealObject private VirtualDisplay virtual;

  /** Whether this shows another display, also once it is released. */
  private boolean mirror() {
    return ReflectionHelpers.getField(virtual, "mGlobal") == null;
  }

  @Implementation
  protected void release() {
    if (mirror()) DisplayMirrors.remove(virtual);
    else Shadow.directlyOn(virtual, VirtualDisplay.class, "release");
  }

  @Implementation
  protected void setSurface(Surface surface) {
    if (mirror()) {
      DisplayMirrors.Mirror mirror = DisplayMirrors.of(virtual);
      if (mirror != null) mirror.surface(surface);
    } else {
      Shadow.directlyOn(
          virtual, VirtualDisplay.class, "setSurface", ClassParameter.from(Surface.class, surface));
    }
  }

  /** A mirror's frames have the size of what they are drawn on, whatever its own is. */
  @Implementation
  protected void resize(int width, int height, int densityDpi) {
    if (mirror()) return;
    Shadow.directlyOn(
        virtual,
        VirtualDisplay.class,
        "resize",
        ClassParameter.from(int.class, width),
        ClassParameter.from(int.class, height),
        ClassParameter.from(int.class, densityDpi));
  }
}
