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
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

/**
 * A window on the glasses' display starts out of touch mode, so its first layout focuses its
 * default view, as on a display nobody touches: a Glimmer card shows its focused highlight before
 * any touchpad stroke. A phone's window stays in touch mode, with nothing focused.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = SimulatorShadowViewRootImpl.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // as the simulator runs: windows start in touch mode
public class GlassesInitialFocusTest {

  private String previousFormFactor;

  @Before
  public void setUp() {
    previousFormFactor = System.getProperty(FormFactor.PROPERTY);
    // An app targeting P or later, as the apps the simulator runs do: a window in touch mode
    // assigns no focus. (The test app's target SDK would otherwise assign it everywhere.)
    ReflectionHelpers.setStaticField(
        ReflectionHelpers.loadClass(
            GlassesInitialFocusTest.class.getClassLoader(), "android.view.ViewRootImpl"),
        "sAlwaysAssignFocus",
        false);
  }

  @After
  public void tearDown() {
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

  @Test
  public void aGlassesWindowStartsWithItsFirstViewFocused() {
    System.setProperty(FormFactor.PROPERTY, "glimmer");
    TwoButtons activity = launch();
    View decor = activity.getWindow().getDecorView();
    assertFalse(decor.isInTouchMode());
    assertTrue(activity.first.isFocused());
    assertEquals(activity.first, decor.findFocus());
  }

  @Test
  public void aPhoneWindowStaysInTouchModeWithNothingFocused() {
    System.setProperty(FormFactor.PROPERTY, "phone");
    TwoButtons activity = launch();
    View decor = activity.getWindow().getDecorView();
    assertTrue(decor.isInTouchMode());
    assertNull(decor.findFocus());
  }
}
