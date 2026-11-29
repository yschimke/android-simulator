package ee.schimke.composeai.simulator;

import android.content.Context;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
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

  private static final int DPAD_DEVICE_ID_BASE = 0x6d00;

  private static final Map<Integer, Integer> devices = new HashMap<>();

  private static final Map<Integer, Integer> dpads = new HashMap<>();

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
    register(
        context,
        id,
        "projection-vnt-" + display,
        "simulator-glasses-touchpad-" + display,
        InputDevice.SOURCE_TOUCHPAD | InputDevice.SOURCE_TOUCH_NAVIGATION,
        display,
        true);
    devices.put(display, id);
    return id;
  }

  /**
   * The glasses' virtual D-pad on display [display], {@code projection-dpad-N} ({@code KEYBOARD |
   * DPAD}), registered the first time: the device a key sent to the glasses' display comes from.
   */
  public static synchronized int dpad(Context context, int display) {
    Integer known = dpads.get(display);
    if (known != null) return known;
    int id = DPAD_DEVICE_ID_BASE + display;
    register(
        context,
        id,
        "projection-dpad-" + display,
        "simulator-glasses-dpad-" + display,
        InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_DPAD,
        display,
        false);
    dpads.put(display, id);
    return id;
  }

  /** Whether [display] is the glasses': the connected glasses' display, or a Glimmer launch's. */
  public static boolean isGlassesDisplay(int display) {
    int glasses = ProjectedGlasses.displayId();
    if (glasses >= 0) return display == glasses;
    return display == Display.DEFAULT_DISPLAY && FormFactor.current() == FormFactor.GLIMMER;
  }

  /**
   * [event], a D-pad key sent to the glasses' display [display], as the glasses' D-pad sends it:
   * from {@code projection-dpad-N}, with its sources. Other keys, and keys that name a device of
   * their own, are returned as they are.
   */
  public static KeyEvent fromDpad(Context context, KeyEvent event, int display) {
    if (!isDpadKey(event.getKeyCode())) return event;
    int from = event.getDeviceId();
    if (from != KeyCharacterMap.VIRTUAL_KEYBOARD && from != 0) return event;
    int id = dpad(context, display);
    KeyEvent dpad =
        new KeyEvent(
            event.getDownTime(),
            event.getEventTime(),
            event.getAction(),
            event.getKeyCode(),
            event.getRepeatCount(),
            event.getMetaState(),
            id,
            event.getScanCode(),
            event.getFlags(),
            InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_DPAD);
    ShadowInputEvent shadow = Shadow.extract(dpad);
    shadow.setDevice(InputDevice.getDevice(id));
    return dpad;
  }

  private static boolean isDpadKey(int code) {
    switch (code) {
      case KeyEvent.KEYCODE_DPAD_UP:
      case KeyEvent.KEYCODE_DPAD_DOWN:
      case KeyEvent.KEYCODE_DPAD_LEFT:
      case KeyEvent.KEYCODE_DPAD_RIGHT:
      case KeyEvent.KEYCODE_DPAD_CENTER:
        return true;
      default:
        return false;
    }
  }

  /**
   * The touchpad gesture a desktop key plays on the glasses' display, the window's stand-in for
   * the glasses' touchpad: → and ← swipe forward and backward, ↑ and ↓ up and down, and Enter or
   * Space taps. Null for any other key, or one pressed with a modifier (the window's shortcuts).
   */
  static String gestureForKey(int awtKeyCode, int modifiersEx) {
    int modifiers =
        java.awt.event.InputEvent.SHIFT_DOWN_MASK
            | java.awt.event.InputEvent.CTRL_DOWN_MASK
            | java.awt.event.InputEvent.ALT_DOWN_MASK
            | java.awt.event.InputEvent.META_DOWN_MASK;
    if ((modifiersEx & modifiers) != 0) return null;
    switch (awtKeyCode) {
      case java.awt.event.KeyEvent.VK_RIGHT:
        return "swipe_forward";
      case java.awt.event.KeyEvent.VK_LEFT:
        return "swipe_backward";
      case java.awt.event.KeyEvent.VK_UP:
        return "swipe_up";
      case java.awt.event.KeyEvent.VK_DOWN:
        return "swipe_down";
      case java.awt.event.KeyEvent.VK_ENTER:
      case java.awt.event.KeyEvent.VK_SPACE:
        return "tap";
      default:
        return null;
    }
  }

  private static boolean windowKeysInstalled;

  /**
   * Plays the arrow keys, Enter and Space pressed in a glasses display's window as touchpad
   * strokes ({@link #gestureForKey}), through {@link SimulatorHooks#touchpad} on the main thread,
   * instead of sending them to the app as keys: a person at the window has the glasses' touchpad
   * under their fingers, not its D-pad. The {@code key} command still sends D-pad keys.
   */
  static synchronized void installWindowKeys() {
    if (windowKeysInstalled || java.awt.GraphicsEnvironment.isHeadless()) return;
    windowKeysInstalled = true;
    java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        .addKeyEventDispatcher(
            e -> {
              Integer display = Displays.displayOf(e.getComponent());
              if (display == null || !isGlassesDisplay(display)) return false;
              if (e.getID() == java.awt.event.KeyEvent.KEY_TYPED) {
                // Enter's and Space's characters, which would otherwise be typed.
                char c = e.getKeyChar();
                return (c == ' ' || c == '\n' || c == '\r') && e.getModifiersEx() == 0;
              }
              String gesture = gestureForKey(e.getKeyCode(), e.getModifiersEx());
              if (gesture == null) return false;
              if (e.getID() == java.awt.event.KeyEvent.KEY_PRESSED) {
                int target = display;
                new Handler(Looper.getMainLooper())
                    .post(() -> SimulatorHooks.touchpad(target, gesture));
              }
              e.consume();
              return true;
            });
  }

  private static void register(
      Context context,
      int id,
      String name,
      String descriptor,
      int sources,
      int display,
      boolean touchpadRanges) {
    try {
      Class<?> builderClass = Class.forName("android.view.InputDevice$Builder");
      Object builder = builderClass.getConstructor().newInstance();
      builderClass.getMethod("setId", int.class).invoke(builder, id);
      builderClass.getMethod("setName", String.class).invoke(builder, name);
      builderClass.getMethod("setDescriptor", String.class).invoke(builder, descriptor);
      builderClass.getMethod("setSources", int.class).invoke(builder, sources);
      builderClass.getMethod("setAssociatedDisplayId", int.class).invoke(builder, display);
      if (touchpadRanges) {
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
      } else {
        builderClass
            .getMethod("setKeyboardType", int.class)
            .invoke(builder, InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC);
      }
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
      System.err.println("glasses: " + name + " not registered: " + cause);
    }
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
