package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.MotionEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** "Show taps" and "Pointer location" drawn into a screenshot, after a swipe. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TouchMarksTest {

  private Application app;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    TouchMarks.reset();
    long t = SystemClock.uptimeMillis();
    TouchMarks.record(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 100, 300, 0));
    TouchMarks.record(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_MOVE, 150, 300, 0));
    TouchMarks.record(MotionEvent.obtain(t, t + 100, MotionEvent.ACTION_UP, 200, 300, 0));
  }

  @AfterEach
  public void tearDown() {
    TouchMarks.reset();
  }

  private static Bitmap white() {
    Bitmap bitmap = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(Color.BLACK);
    return bitmap;
  }

  @Test
  public void offDrawsNothing() {
    Bitmap bitmap = white();
    assertSame(bitmap, TouchMarks.draw(bitmap, app.getContentResolver(), 1f));
    assertEquals(Color.BLACK, bitmap.getPixel(200, 300));
  }

  @Test
  public void showTapsDrawsADiscWhereTheFingerLifted() {
    Settings.System.putInt(app.getContentResolver(), TouchMarks.SHOW_TOUCHES, 1);
    Bitmap out = TouchMarks.draw(white(), app.getContentResolver(), 1f);
    assertNotEquals(Color.BLACK, out.getPixel(200, 300));
    assertEquals(Color.BLACK, out.getPixel(100, 300));
  }

  @Test
  public void pointerLocationDrawsTheTrailAndTheStrip() {
    Settings.System.putInt(app.getContentResolver(), TouchMarks.POINTER_LOCATION, 1);
    Bitmap out = TouchMarks.draw(white(), app.getContentResolver(), 1f);
    // The trail from the down to the up, the crosshair, and the strip along the top.
    assertNotEquals(Color.BLACK, out.getPixel(125, 300));
    assertNotEquals(Color.BLACK, out.getPixel(200, 500));
    assertNotEquals(Color.BLACK, out.getPixel(390, 2));
  }

  @Test
  public void hoversScrollsAndAMouseAreNoFinger() {
    TouchMarks.reset();
    long t = SystemClock.uptimeMillis();
    TouchMarks.record(MotionEvent.obtain(t, t, MotionEvent.ACTION_HOVER_MOVE, 100, 300, 0));
    TouchMarks.record(MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 100, 300, 0));
    TouchMarks.record(MotionEvent.obtain(t, t, MotionEvent.ACTION_MOVE, 100, 300, 0));
    MotionEvent mouse = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 100, 300, 0);
    mouse.setSource(android.view.InputDevice.SOURCE_MOUSE);
    TouchMarks.record(mouse);
    Settings.System.putInt(app.getContentResolver(), TouchMarks.SHOW_TOUCHES, 1);
    Settings.System.putInt(app.getContentResolver(), TouchMarks.POINTER_LOCATION, 1);
    Bitmap bitmap = white();
    assertSame("no finger went down", bitmap, TouchMarks.draw(bitmap, app.getContentResolver(), 1f));
  }

  @Test
  public void aLiftedFingerOfTwoIsNoLongerDrawn() {
    TouchMarks.reset();
    long t = SystemClock.uptimeMillis();
    TouchMarks.record(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 100, 300, 0));
    TouchMarks.record(twoFingers(t, MotionEvent.ACTION_POINTER_DOWN));
    TouchMarks.record(twoFingers(t, MotionEvent.ACTION_POINTER_UP));
    Settings.System.putInt(app.getContentResolver(), TouchMarks.SHOW_TOUCHES, 1);
    Bitmap out = TouchMarks.draw(white(), app.getContentResolver(), 1f);
    assertNotEquals("the finger still down", Color.BLACK, out.getPixel(100, 300));
    assertEquals("the finger that lifted", Color.BLACK, out.getPixel(300, 300));
  }

  /** Fingers at (100, 300) and (300, 300), [action] for the second. */
  private static MotionEvent twoFingers(long t, int action) {
    MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[2];
    MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
    for (int i = 0; i < 2; i++) {
      properties[i] = new MotionEvent.PointerProperties();
      properties[i].id = i;
      properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
      coords[i] = new MotionEvent.PointerCoords();
      coords[i].x = 100 + 200 * i;
      coords[i].y = 300;
    }
    int indexed = action | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    return MotionEvent.obtain(
        t, t, indexed, 2, properties, coords, 0, 0, 1f, 1f, 0, 0,
        android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
  }
}
