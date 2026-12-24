package ee.schimke.composeai.simulator.apksim.glasses;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import dev.apksim.plugin.AppDisplay;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The glasses' touchpad, {@code projection-vnt-N}: SOURCE_TOUCH_NAVIGATION events, which the
 * focused view gets, as it does keys. Compose reads the device's ranges to see that X is the way
 * along.
 */
final class Touchpad {
  /** Its ranges, and how far a stroke of the emulator's goes in them (forward is +X, up is -Y). */
  private static final int PAD_X = 1541, PAD_Y = 296, STROKE_X = 220, STROKE_Y = 80;

  private static final long STROKE_MS = 150, TAP_MS = 50;

  /** The glasses' screen now, or null. */
  private final Supplier<AppDisplay> screen;

  private final Handler main = new Handler(Looper.getMainLooper());

  /** When the last stroke asked for is over. */
  private long ends;

  Touchpad(Supplier<AppDisplay> screen) {
    this.screen = screen;
  }

  void tap() {
    stroke(0, 0);
  }

  /** False: no such way. */
  boolean swipe(String way) {
    switch (way) {
      case "forward" -> stroke(STROKE_X, 0);
      case "backward" -> stroke(-STROKE_X, 0);
      case "up" -> stroke(0, -STROKE_Y);
      case "down" -> stroke(0, STROKE_Y);
      default -> {
        return false;
      }
    }
    return true;
  }

  private void stroke(int dx, int dy) {
    AppDisplay to = screen.get();
    int source = InputDevice.SOURCE_TOUCH_NAVIGATION;
    InputDevice pad =
        to.inputDevice(
            "projection-vnt-" + to.id(),
            source | InputDevice.SOURCE_TOUCHPAD,
            source,
            Map.of(
                MotionEvent.AXIS_X,
                (float) PAD_X,
                MotionEvent.AXIS_Y,
                (float) PAD_Y,
                MotionEvent.AXIS_PRESSURE,
                1f));
    float x = (PAD_X + 1 - dx) / 2f, y = (PAD_Y + 1 - dy) / 2f;
    boolean tap = dx == 0 && dy == 0;
    // After the stroke before it, whose command was answered at its start.
    long down = Math.max(SystemClock.uptimeMillis(), ends), ms = tap ? TAP_MS : STROKE_MS;
    ends = down + ms + 1;
    int steps = tap ? 0 : (int) (ms / 16);
    main.postAtTime(() -> touch(pad, to, down, MotionEvent.ACTION_DOWN, x, y), down);
    for (int i = 1; i <= steps; i++) {
      float f = i / (float) steps;
      main.postAtTime(
          () -> touch(pad, to, down, MotionEvent.ACTION_MOVE, x + dx * f, y + dy * f),
          down + ms * i / (steps + 1));
    }
    main.postAtTime(() -> touch(pad, to, down, MotionEvent.ACTION_UP, x + dx, y + dy), down + ms);
  }

  /**
   * {@code to}: the display the stroke began on. The rest of it is dropped if the glasses went
   * meanwhile.
   */
  private void touch(InputDevice pad, AppDisplay to, long down, int action, float x, float y) {
    if (to != screen.get()) return;
    MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
    p.toolType = MotionEvent.TOOL_TYPE_FINGER;
    MotionEvent.PointerCoords at = new MotionEvent.PointerCoords();
    at.x = x;
    at.y = y;
    at.size = 1f;
    at.pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
    MotionEvent e =
        MotionEvent.obtain(
            down,
            SystemClock.uptimeMillis(),
            action,
            1,
            new MotionEvent.PointerProperties[] {p},
            new MotionEvent.PointerCoords[] {at},
            0,
            0,
            1f,
            1f,
            pad.getId(),
            0,
            InputDevice.SOURCE_TOUCH_NAVIGATION,
            0);
    to.motion(e, pad);
    e.recycle();
  }
}
