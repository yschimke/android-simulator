package ee.schimke.composeai.simulator;

import android.content.Context;
import android.hardware.input.InputManager;
import android.view.Display;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowInputEvent;
import org.robolectric.shadows.ShadowInputManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * The AI glasses' touchpad, as the phone sees it: Glasses Core, the glasses' companion, attaches a
 * virtual navigation touchpad to each glasses display ({@code projection-vnt-N}: sources {@code
 * TOUCHPAD | TOUCH_NAVIGATION}, raw X 0–1541 and Y 0–296, the glasses' own touchpad) and replays
 * the glasses' touches from it. A stroke from it is a {@code SOURCE_TOUCH_NAVIGATION} {@code
 * MotionEvent}, which goes to the focused view as a key does; Compose turns it into an indirect
 * pointer event for the focused node, where Jetpack Compose Glimmer reads a swipe forward or
 * backward along X (the device's ranges make X the primary axis) and a short press as a click.
 *
 * <p>The strokes are the AI glasses emulator's: a swipe moves 220 touchpad pixels along X in 150
 * ms, forward along +X (on the glasses, a stroke of -201 px along X is {@code SWIPE_BACKWARD}),
 * or 80 along Y, up along -Y.
 */
public final class GlassesTouchpad {

  /** The glasses touchpad's raw ranges, from the AI glasses emulator. */
  public static final int MAX_X = 1541;

  public static final int MAX_Y = 296;

  /** Device ids clear of the ones Robolectric and the simulator's other devices use. */
  private static final int DEVICE_ID_BASE = 0x6c00;

  private static final Map<Integer, Integer> devices = new HashMap<>();

  private GlassesTouchpad() {}

  /**
   * Where a touchpad stroke goes when the command names no display: the connected glasses'
   * projected display, or the default display (a Glimmer app launched on its own).
   */
  public static int defaultDisplay() {
    int glasses = ProjectedGlasses.displayId();
    return glasses >= 0 ? glasses : Display.DEFAULT_DISPLAY;
  }

  /** A named stroke: its start and end in touchpad coordinates, {x1, y1, x2, y2}. */
  public static float[] gesture(String name) {
    float cx = (MAX_X + 1) / 2f;
    float cy = (MAX_Y + 1) / 2f;
    // The emulator's glasses logged strokes of 201 and 268 px along X, and 59 to 75 px along Y.
    float half = 110f;
    float halfY = 40f;
    switch (name.toLowerCase(Locale.ROOT).replace('-', '_')) {
      case "tap":
        return new float[] {cx, cy, cx, cy};
      case "swipe_forward":
      case "forward":
        return new float[] {cx - half, cy, cx + half, cy};
      case "swipe_backward":
      case "backward":
        return new float[] {cx + half, cy, cx - half, cy};
      case "swipe_up":
      case "up":
        return new float[] {cx, cy + halfY, cx, cy - halfY};
      case "swipe_down":
      case "down":
        return new float[] {cx, cy - halfY, cx, cy + halfY};
      default:
        throw new IllegalArgumentException(
            "touchpad gesture "
                + name
                + ": one of tap, swipe_forward, swipe_backward, swipe_up, swipe_down");
    }
  }

  /**
   * The touchpad on display [display], registered with the input manager the first time, so that
   * {@code MotionEvent.getDevice()} returns it with its motion ranges: Compose picks a stroke's
   * primary axis from them.
   */
  public static synchronized int device(Context context, int display) {
    Integer known = devices.get(display);
    if (known != null) return known;
    int id = DEVICE_ID_BASE + display;
    try {
      Class<?> builderClass = Class.forName("android.view.InputDevice$Builder");
      Object builder = builderClass.getConstructor().newInstance();
      builderClass.getMethod("setId", int.class).invoke(builder, id);
      builderClass.getMethod("setName", String.class).invoke(builder, "projection-vnt-" + display);
      builderClass
          .getMethod("setDescriptor", String.class)
          .invoke(builder, "simulator-glasses-touchpad-" + display);
      builderClass
          .getMethod("setSources", int.class)
          .invoke(builder, InputDevice.SOURCE_TOUCHPAD | InputDevice.SOURCE_TOUCH_NAVIGATION);
      builderClass.getMethod("setAssociatedDisplayId", int.class).invoke(builder, display);
      var range =
          builderClass.getMethod(
              "addMotionRange",
              int.class,
              int.class,
              float.class,
              float.class,
              float.class,
              float.class,
              float.class);
      int source = InputDevice.SOURCE_TOUCH_NAVIGATION;
      range.invoke(builder, MotionEvent.AXIS_X, source, 0f, (float) MAX_X, 0f, 0f, 0f);
      range.invoke(builder, MotionEvent.AXIS_Y, source, 0f, (float) MAX_Y, 0f, 0f, 0f);
      range.invoke(builder, MotionEvent.AXIS_PRESSURE, source, 0f, 1f, 0f, 0f, 0f);
      InputDevice device = (InputDevice) builderClass.getMethod("build").invoke(builder);
      ShadowInputManager shadow = Shadow.extract(context.getSystemService(InputManager.class));
      shadow.addInputDevice(device);
      // From API 34 InputDevice.getDevice reads InputManagerGlobal's devices, which Robolectric's
      // InputManager shadow does not reach.
      Class<?> globalClass = Class.forName("android.hardware.input.InputManagerGlobal");
      Object global = ReflectionHelpers.callStaticMethod(globalClass, "getInstance");
      ReflectionHelpers.callInstanceMethod(global, "getInputDeviceIds");
      android.util.SparseArray<InputDevice> globalDevices =
          ReflectionHelpers.getField(global, "mInputDevices");
      if (globalDevices != null) globalDevices.put(id, device);
    } catch (ReflectiveOperationException | RuntimeException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      System.err.println("glasses: touchpad device not registered: " + cause);
    }
    devices.put(display, id);
    return id;
  }

  /** One event of a stroke from touchpad [deviceId], at touchpad coordinates [x], [y]. */
  public static MotionEvent event(
      int deviceId, long downTime, long eventTime, int action, float x, float y) {
    MotionEvent.PointerProperties[] properties = {new MotionEvent.PointerProperties()};
    properties[0].id = 0;
    properties[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
    MotionEvent.PointerCoords[] coords = {new MotionEvent.PointerCoords()};
    coords[0].x = x;
    coords[0].y = y;
    coords[0].pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
    coords[0].size = 1f;
    MotionEvent event =
        MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            deviceId,
            0,
            InputDevice.SOURCE_TOUCH_NAVIGATION,
            0);
    // Robolectric's InputEvent shadow answers getDevice() from a field of its own, not by id.
    ShadowInputEvent shadow = Shadow.extract(event);
    shadow.setDevice(InputDevice.getDevice(deviceId));
    return event;
  }
}
