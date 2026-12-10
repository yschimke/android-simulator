package ee.schimke.composeai.simulator.shadows;

import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.DisplayCutout;
import ee.schimke.composeai.simulator.DisplayCutouts;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowInsetsState;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * {@code InsetsState} (hidden) with the default display's cutout ({@link DisplayCutouts}), as a
 * device's window manager hands every window one. Robolectric's {@code SystemUi} fills a window's
 * insets state with its status and navigation bars and never a cutout, so {@code
 * WindowInsets.getDisplayCutout()} was always null and {@code WindowInsetsCompat.Type
 * .displayCutout()} always empty.
 *
 * <p>{@code SystemUi} sets the window's frame as the state's display frame and then its bars: here
 * the display frame becomes the whole display, as a device's is, and the cutout is set on it, so
 * {@code InsetsState.calculateInsets} reports the part of the cutout the window's frame
 * overlaps: all of it for an edge-to-edge window, none for one laid out below the status bar.
 * Extends Robolectric's shadow, which {@code SystemUi} casts to; added to the shadow map by {@code
 * SimulatorSandbox}.
 */
@Implements(className = "android.view.InsetsState", minSdk = 31, isInAndroidSdk = false)
public class SimulatorShadowInsetsState extends ShadowInsetsState {

  @RealObject private Object state;

  @Implementation(minSdk = 31)
  protected void setDisplayFrame(Rect frame) {
    Rect target = frame;
    DisplayCutout cutout = DisplayCutouts.active() ? DisplayCutouts.cutout() : null;
    Rect display = cutout == null || !onDefaultDisplay() ? null : defaultDisplay();
    if (display != null && frame != null && display.contains(frame)) target = display;
    Shadow.directlyOn(
        state, stateClass(), "setDisplayFrame", ClassParameter.from(Rect.class, target));
    if (display != null && target == display) {
      setCutout(cutout);
      cutoutSources(display, cutout);
    } else if (DisplayCutouts.everActive()) {
      // The state is the window's, kept across relayouts: a cutout taken away goes from it too.
      setCutout(ReflectionHelpers.getStaticField(DisplayCutout.class, "NO_CUTOUT"));
      cutoutSources(null, null);
    }
  }

  /**
   * The {@code displayCutout()} insets sources a device's window manager adds beside the cutout
   * itself ({@code DisplayFrames.update}): one per side the cutout's safe insets (waterfall
   * edges among them) reach in from, from the display's edge to the safe area. Without them
   * {@code WindowInsets.getInsets(Type.displayCutout())} stays empty even with a cutout, and so do
   * {@code WindowInsets.Type.displayCutout()} and Compose's {@code WindowInsets.displayCutout}.
   * Android 14 (API 34) on, a source's id is {@code InsetsSource.createId}'s; on 12 and 13 (API 31
   * to 33) it is one of the fixed {@code ITYPE_*_DISPLAY_CUTOUT} types. Null [display] takes them
   * away.
   */
  private void cutoutSources(Rect display, DisplayCutout cutout) {
    try {
      int type = android.view.WindowInsets.Type.displayCutout();
      Class<?> sourceClass =
          Class.forName("android.view.InsetsSource", false, state.getClass().getClassLoader());
      Rect[] frames = new Rect[4];
      if (display != null && cutout != null) {
        Rect safe =
            new Rect(
                display.left + cutout.getSafeInsetLeft(),
                display.top + cutout.getSafeInsetTop(),
                display.right - cutout.getSafeInsetRight(),
                display.bottom - cutout.getSafeInsetBottom());
        if (safe.left > display.left) {
          frames[0] = new Rect(display.left, display.top, safe.left, display.bottom);
        }
        if (safe.top > display.top) {
          frames[1] = new Rect(display.left, display.top, display.right, safe.top);
        }
        if (safe.right < display.right) {
          frames[2] = new Rect(safe.right, display.top, display.right, display.bottom);
        }
        if (safe.bottom < display.bottom) {
          frames[3] = new Rect(display.left, safe.bottom, display.right, display.bottom);
        }
      }
      // API 34 on: an id from InsetsSource.createId; API 31 to 33: the fixed cutout types.
      boolean createIds = hasCreateId(sourceClass);
      String[] fixed = {
        "ITYPE_LEFT_DISPLAY_CUTOUT",
        "ITYPE_TOP_DISPLAY_CUTOUT",
        "ITYPE_RIGHT_DISPLAY_CUTOUT",
        "ITYPE_BOTTOM_DISPLAY_CUTOUT"
      };
      for (int side = 0; side < 4; side++) {
        int id =
            createIds
                ? ReflectionHelpers.callStaticMethod(
                    sourceClass,
                    "createId",
                    ClassParameter.from(Object.class, null),
                    ClassParameter.from(int.class, side),
                    ClassParameter.from(int.class, type))
                : ReflectionHelpers.<Integer>getStaticField(state.getClass(), fixed[side]);
        if (frames[side] == null) {
          ReflectionHelpers.callInstanceMethod(
              state, "removeSource", ClassParameter.from(int.class, id));
          continue;
        }
        Object source =
            createIds
                ? ReflectionHelpers.callInstanceMethod(
                    state,
                    "getOrCreateSource",
                    ClassParameter.from(int.class, id),
                    ClassParameter.from(int.class, type))
                : ReflectionHelpers.callInstanceMethod(
                    state, "getSource", ClassParameter.from(int.class, id));
        ReflectionHelpers.callInstanceMethod(
            source, "setFrame", ClassParameter.from(Rect.class, frames[side]));
        ReflectionHelpers.callInstanceMethod(
            source, "setVisible", ClassParameter.from(boolean.class, true));
      }
    } catch (ClassNotFoundException | RuntimeException e) {
      // Not on this Android: the cutout itself (getDisplayCutout) is still there.
    }
  }

  private static boolean hasCreateId(Class<?> sourceClass) {
    for (java.lang.reflect.Method method : sourceClass.getDeclaredMethods()) {
      if (method.getName().equals("createId")) return true;
    }
    return false;
  }

  private void setCutout(DisplayCutout cutout) {
    ReflectionHelpers.callInstanceMethod(
        state, "setDisplayCutout", ClassParameter.from(DisplayCutout.class, cutout));
  }

  private Class<Object> stateClass() {
    @SuppressWarnings("unchecked")
    Class<Object> type = (Class<Object>) state.getClass();
    return type;
  }

  /**
   * Whether the window this state belongs to is on the default display, the only one with a
   * cutout. Robolectric's window session keeps each window's state beside its display id ({@code
   * WindowSessionDelegate.windows}); a state found there on another display gets none, whatever its
   * frame. One not found (a Robolectric that keeps them elsewhere) is taken to be on it, as is any
   * window a frame on the default display contains.
   */
  private boolean onDefaultDisplay() {
    try {
      Class<?> global =
          Class.forName("android.view.WindowManagerGlobal", false, state.getClass().getClassLoader());
      Object shadow = Shadow.extract(ReflectionHelpers.callStaticMethod(global, "getInstance"));
      Object delegate = ReflectionHelpers.getField(shadow, "windowSessionDelegate");
      if (delegate == null) return true;
      java.util.Map<?, ?> windows = ReflectionHelpers.getField(delegate, "windows");
      for (Object info : windows.values()) {
        if (ReflectionHelpers.getField(info, "insetsState") == state) {
          int displayId = ReflectionHelpers.getField(info, "displayId");
          return displayId == Display.DEFAULT_DISPLAY;
        }
      }
    } catch (ClassNotFoundException | RuntimeException e) {
      // Fall back to the frame alone.
    }
    return true;
  }

  /** The default display's bounds, or null. */
  private static Rect defaultDisplay() {
    DisplayManager manager =
        RuntimeEnvironment.getApplication().getSystemService(DisplayManager.class);
    Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
    if (display == null) return null;
    Point size = new Point();
    display.getRealSize(size);
    return new Rect(0, 0, size.x, size.y);
  }
}
