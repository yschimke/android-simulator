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
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** "Show taps" and "Pointer location" drawn into a screenshot, after a swipe. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TouchMarksTest {

  private Application app;

  @Before
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    TouchMarks.reset();
    long t = SystemClock.uptimeMillis();
    TouchMarks.record(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 100, 300, 0));
    TouchMarks.record(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_MOVE, 150, 300, 0));
    TouchMarks.record(MotionEvent.obtain(t, t + 100, MotionEvent.ACTION_UP, 200, 300, 0));
  }

  @After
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
}
