package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.os.Bundle;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowViewRootImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

/**
 * A window on a display with no touchscreen (the glasses', a TV's) starts out of touch mode, so its
 * first layout focuses its default view: a Glimmer card shows its focused highlight before any
 * touchpad stroke, and a TV app's first item is focused before any D-pad press. A phone's or a
 * car's window, on a touchscreen, stays in touch mode with nothing focused; the car panel's
 * Touchscreen toggle turns a car's touchscreen off, as in a car with a rotary controller alone.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowViewRootImpl.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // as the simulator runs: windows start in touch mode
public class UntouchedDisplayFocusTest {

  private String previousFormFactor;

  @BeforeEach
  public void setUp() {
    previousFormFactor = System.getProperty(FormFactor.PROPERTY);
    // An app targeting P or later, as the apps the simulator runs do: a window in touch mode
    // assigns no focus. (The test app's target SDK would otherwise assign it everywhere.)
    ReflectionHelpers.setStaticField(
        ReflectionHelpers.loadClass(
            UntouchedDisplayFocusTest.class.getClassLoader(), "android.view.ViewRootImpl"),
        "sAlwaysAssignFocus",
        false);
  }

  @AfterEach
  public void tearDown() throws Exception {
    Displays.setCarTouchscreen(true);
    if (previousFormFactor == null) System.clearProperty(FormFactor.PROPERTY);
    else System.setProperty(FormFactor.PROPERTY, previousFormFactor);
  }

  /** Two focusable views that, like Compose's, take focus only outside touch mode. */
  public static class TwoButtons extends Activity {
    Button first;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
      super.onCreate(savedInstanceState);
      LinearLayout layout = new LinearLayout(this);
      layout.setOrientation(LinearLayout.VERTICAL);
      first = new Button(this);
      first.setText("First");
      Button second = new Button(this);
      second.setText("Second");
      layout.addView(first);
      layout.addView(second);
      setContentView(layout);
    }
  }

  private TwoButtons launch() {
    TwoButtons activity = Robolectric.buildActivity(TwoButtons.class).setup().get();
    shadowOf(Looper.getMainLooper()).idle();
    return activity;
  }

  private void assertStartsFocused(String formFactor) {
    System.setProperty(FormFactor.PROPERTY, formFactor);
    TwoButtons activity = launch();
    View decor = activity.getWindow().getDecorView();
    assertFalse(decor.isInTouchMode());
    assertTrue(activity.first.isFocused());
    assertEquals(activity.first, decor.findFocus());
  }

  private void assertStartsInTouchMode(String formFactor) {
    System.setProperty(FormFactor.PROPERTY, formFactor);
    TwoButtons activity = launch();
    View decor = activity.getWindow().getDecorView();
    assertTrue(decor.isInTouchMode());
    assertNull(decor.findFocus());
  }

  @Test
  public void aGlassesWindowStartsWithItsFirstViewFocused() {
    assertStartsFocused("glimmer");
  }

  @Test
  public void aTvWindowStartsWithItsFirstViewFocused() {
    assertStartsFocused("tv");
  }

  @Test
  public void aPhoneWindowStaysInTouchModeWithNothingFocused() {
    assertStartsInTouchMode("phone");
  }

  @Test
  public void aCarWindowStaysInTouchModeWithNothingFocused() {
    assertStartsInTouchMode("car");
  }

  @Test
  public void aCarWithItsTouchscreenOffStartsWithItsFirstViewFocused() throws Exception {
    Displays.setCarTouchscreen(false);
    assertStartsFocused("car");
  }

  @Test
  public void theCarTouchscreenToggleMovesARunningWindowInAndOutOfTouchMode() throws Exception {
    System.setProperty(FormFactor.PROPERTY, "car");
    TwoButtons activity = launch();
    View decor = activity.getWindow().getDecorView();
    assertTrue(decor.isInTouchMode());

    Displays.setCarTouchscreen(false);
    assertFalse(decor.isInTouchMode());
    assertEquals(activity.first, decor.findFocus());

    Displays.setCarTouchscreen(true);
    assertTrue(decor.isInTouchMode());
    assertNull(decor.findFocus());
  }
}
