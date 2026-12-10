package ee.schimke.composeai.simulator;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Developer options' "Show taps" ({@code system show_touches}) and "Pointer location" ({@code
 * system pointer_location}), drawn into the default display's screenshots as the system draws them
 * over the screen: a disc under each finger, and a strip of the pointer's coordinates over its
 * gesture's trail with crosshairs at its end. A screenshot comes after the gesture it shows, so a
 * finger lifted in the last second is still drawn.
 *
 * <p>The touches are those injected into the default display ({@link Displays#inject}).
 */
final class TouchMarks {

  static final String SHOW_TOUCHES = "show_touches";
  static final String POINTER_LOCATION = "pointer_location";

  /** How long after a finger lifts its disc and crosshairs are still drawn, in ms. */
  static final long LINGER_MS = 1_000;

  private static final Object LOCK = new Object();
  private static final List<float[]> trail = new ArrayList<>();
  private static float[][] pointers = new float[0][];
  private static boolean down;
  private static long upAt = Long.MIN_VALUE;
  private static int maxPointers;

  private TouchMarks() {}

  static void record(MotionEvent event) {
    if (!touch(event)) return;
    synchronized (LOCK) {
      int action = event.getActionMasked();
      // A move with no finger down is no gesture (a hover a source sent as one).
      if (action == MotionEvent.ACTION_MOVE && !down) return;
      if (action == MotionEvent.ACTION_DOWN) {
        trail.clear();
        maxPointers = 0;
      }
      int count = event.getPointerCount();
      maxPointers = Math.max(maxPointers, count);
      // A pointer up still carries the finger that lifted: it is no longer held down.
      int lifted = action == MotionEvent.ACTION_POINTER_UP ? event.getActionIndex() : -1;
      float[][] now = new float[lifted < 0 ? count : count - 1][];
      for (int i = 0, n = 0; i < count; i++) {
        if (i != lifted) now[n++] = new float[] {event.getX(i), event.getY(i)};
      }
      pointers = now;
      for (int h = 0; h < event.getHistorySize(); h++) {
        trail.add(new float[] {event.getHistoricalX(0, h), event.getHistoricalY(0, h)});
      }
      trail.add(new float[] {event.getX(0), event.getY(0)});
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        down = false;
        upAt = SystemClock.uptimeMillis();
      } else {
        down = true;
      }
    }
  }

  /**
   * Whether [event] is a finger's, as a device's touch marks and pointer location draw: a down,
   * move, up or cancel, not a hover, scroll or button, and not from a mouse (an event with no
   * source, as an injected one may have, counts as a finger's).
   */
  static boolean touch(MotionEvent event) {
    switch (event.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
      case MotionEvent.ACTION_MOVE:
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
      case MotionEvent.ACTION_POINTER_DOWN:
      case MotionEvent.ACTION_POINTER_UP:
        break;
      default:
        return false;
    }
    return !event.isFromSource(InputDevice.SOURCE_MOUSE)
        && !event.isFromSource(InputDevice.SOURCE_TOUCHPAD);
  }

  /** Forgets the last gesture (a test's reset). */
  static void reset() {
    synchronized (LOCK) {
      trail.clear();
      pointers = new float[0][];
      down = false;
      upAt = Long.MIN_VALUE;
      maxPointers = 0;
    }
  }

  static boolean on(ContentResolver resolver, String key) {
    return Settings.System.getInt(resolver, key, 0) != 0;
  }

  /**
   * Draws what the settings turn on over [bitmap], a screenshot at [density]; returns it, or a
   * mutable copy when it was not mutable.
   */
  static Bitmap draw(Bitmap bitmap, ContentResolver resolver, float density) {
    boolean touches = on(resolver, SHOW_TOUCHES);
    boolean location = on(resolver, POINTER_LOCATION);
    if (!touches && !location) return bitmap;
    synchronized (LOCK) {
      if (trail.isEmpty()) return bitmap;
      boolean recent = down || SystemClock.uptimeMillis() - upAt <= LINGER_MS;
      if (touches && !location && !recent) return bitmap;
      Bitmap out = bitmap.isMutable() ? bitmap : bitmap.copy(Bitmap.Config.ARGB_8888, true);
      Canvas canvas = new Canvas(out);
      if (location) drawPointerLocation(canvas, out.getWidth(), density, recent);
      if (touches && recent) drawTouches(canvas, density);
      if (out != bitmap) bitmap.recycle();
      return out;
    }
  }

  private static void drawTouches(Canvas canvas, float density) {
    Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    fill.setColor(Color.argb(0x80, 0xFF, 0xFF, 0xFF));
    Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    ring.setStyle(Paint.Style.STROKE);
    ring.setStrokeWidth(Math.max(1f, density));
    ring.setColor(Color.argb(0xA0, 0x60, 0x60, 0x60));
    float radius = 18 * density;
    for (float[] p : pointers) {
      canvas.drawCircle(p[0], p[1], radius, fill);
      canvas.drawCircle(p[0], p[1], radius, ring);
    }
  }

  private static void drawPointerLocation(
      Canvas canvas, int width, float density, boolean recent) {
    Paint path = new Paint(Paint.ANTI_ALIAS_FLAG);
    path.setStyle(Paint.Style.STROKE);
    path.setStrokeWidth(Math.max(1f, 2 * density));
    path.setColor(Color.rgb(0x42, 0x85, 0xF4));
    Path line = new Path();
    float[] first = trail.get(0);
    line.moveTo(first[0], first[1]);
    for (int i = 1; i < trail.size(); i++) line.lineTo(trail.get(i)[0], trail.get(i)[1]);
    canvas.drawPath(line, path);
    float[] last = trail.get(trail.size() - 1);
    if (recent) {
      Paint cross = new Paint();
      cross.setStrokeWidth(Math.max(1f, density));
      cross.setColor(Color.argb(0xC0, 0x42, 0x85, 0xF4));
      canvas.drawLine(0, last[1], width, last[1], cross);
      canvas.drawLine(last[0], 0, last[0], canvas.getHeight(), cross);
    }
    // The strip along the top, as the system's: pointers down / most, then X and Y.
    float strip = 16 * density;
    Paint background = new Paint();
    background.setColor(Color.argb(0xC0, 0xFF, 0xFF, 0xFF));
    canvas.drawRect(0, 0, width, strip, background);
    Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    text.setColor(Color.BLACK);
    text.setTextSize(11 * density);
    String label =
        String.format(
            Locale.US,
            "P: %d / %d    X: %.1f    Y: %.1f",
            down ? pointers.length : 0,
            maxPointers,
            last[0],
            last[1]);
    canvas.drawText(label, 4 * density, strip - 4 * density, text);
  }
}
