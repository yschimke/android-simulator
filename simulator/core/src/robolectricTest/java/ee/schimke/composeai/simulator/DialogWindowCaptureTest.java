package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DialogWindowCaptureTest {

  private String previousUseRequestedSize;

  @BeforeEach
  public void setUp() {
    previousUseRequestedSize = System.getProperty("robolectric.windowManager.useRequestedSize");
    System.setProperty("robolectric.windowManager.useRequestedSize", "true");
  }

  @AfterEach
  public void tearDown() {
    if (previousUseRequestedSize == null) {
      System.clearProperty("robolectric.windowManager.useRequestedSize");
    } else {
      System.setProperty("robolectric.windowManager.useRequestedSize", previousUseRequestedSize);
    }
  }

  @Test
  public void dialogIsCenteredAndDimsBackgroundInCapture() throws Exception {
    ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
    Activity activity = controller.get();
    View background = new View(activity);
    background.setBackgroundColor(Color.WHITE);
    activity.setContentView(
        background,
        new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    Dialog dialog = new Dialog(activity);
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
    View box = new View(activity);
    box.setBackgroundColor(Color.RED);
    dialog.setContentView(box, new ViewGroup.LayoutParams(120, 80));
    Window window = dialog.getWindow();
    assertNotNull(window);
    window.setBackgroundDrawable(null);
    WindowManager.LayoutParams lp = window.getAttributes();
    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
    lp.gravity = Gravity.CENTER;
    lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
    lp.dimAmount = 0.5f;
    window.setAttributes(lp);
    dialog.show();
    ShadowLooper.idleMainLooper();

    int[] xy = new int[2];
    window.getDecorView().getLocationOnScreen(xy);
    assertTrue("dialog should be horizontally centered, got x=" + xy[0], xy[0] > 50);
    assertTrue("dialog should be vertically centered, got y=" + xy[1], xy[1] > 100);

    Bitmap capture = Displays.capture(Display.DEFAULT_DISPLAY);
    assertNotNull(capture);
    // Pixel to the left of the centered dialog is over the white activity content, dimmed by ~50%
    // black scrim -> gray (~128).
    int bg = capture.getPixel(10, capture.getHeight() / 2);
    assertTrue(
        "background pixel should be dimmed (not pure white), got r=" + Color.red(bg),
        Color.red(bg) > 80 && Color.red(bg) < 175);
    // Center pixel is the red dialog itself.
    int center = capture.getPixel(capture.getWidth() / 2, capture.getHeight() / 2);
    assertTrue(
        "center pixel should be red dialog, got " + Integer.toHexString(center),
        Color.red(center) > 200 && Color.green(center) < 50 && Color.blue(center) < 50);
    capture.recycle();

    dialog.dismiss();
    controller.destroy();
  }
}
