package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Dialog;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowInstrumentation;
import org.robolectric.shadows.ShadowLooper;

/** The windows {@link SimulatorShadowUiAutomation} lists, and the nodes read from them. */
@ExtendWith(RobolectricExtension.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = 35,
    qualifiers = "w360dp-h640dp-mdpi",
    shadows = {
      SimulatorShadowUiAutomation.class,
      SimulatorShadowAccessibilityManager.class,
      SimulatorShadowAccessibilityNodeInfo.class,
      SimulatorShadowAccessibilityWindowInfo.class
    })
public class SimulatorShadowUiAutomationTest {

  private UiAutomation automation;
  private Activity activity;

  @BeforeEach
  public void setUp() {
    AccessibilityManager manager =
        RuntimeEnvironment.getApplication().getSystemService(AccessibilityManager.class);
    Shadows.shadowOf(manager).setEnabled(true);
    automation = ShadowInstrumentation.getInstrumentation().getUiAutomation();
    activity = Robolectric.buildActivity(Activity.class).setup().get();
    activity.setContentView(text("under"));
    ShadowLooper.idleMainLooper();
  }

  private TextView text(String text) {
    TextView view = new TextView(activity);
    view.setText(text);
    return view;
  }

  private void retrieveWindows() {
    AccessibilityServiceInfo info = automation.getServiceInfo();
    info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
    automation.setServiceInfo(info);
  }

  private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String text) {
    if (node == null) return null;
    if (text.contentEquals(node.getText() == null ? "" : node.getText())) return node;
    for (int i = 0; i < node.getChildCount(); i++) {
      AccessibilityNodeInfo found =
          find(node.getChild(i, AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE), text);
      if (found != null) return found;
    }
    return null;
  }

  @Test
  public void windowsAreListedOnlyWhenTheServiceAsksForThem() {
    assertTrue(automation.getWindows().isEmpty());
    retrieveWindows();
    AccessibilityWindowInfo window = automation.getWindows().get(0);
    assertEquals(AccessibilityWindowInfo.TYPE_APPLICATION, window.getType());
    assertTrue(window.isActive());
    assertNotNull(find(window.getRoot(), "under"));
  }

  @Test
  public void aDialogHidesTheActivityAndItsNodesAreWhereTheyAreOnTheScreen() {
    AccessibilityNodeInfo before = automation.getRootInActiveWindow();
    Dialog dialog = new Dialog(activity);
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
    FrameLayout content = new FrameLayout(activity);
    content.addView(text("over"), new ViewGroup.LayoutParams(100, 40));
    dialog.setContentView(content, new ViewGroup.LayoutParams(120, 80));
    Window window = dialog.getWindow();
    window.setBackgroundDrawable(null);
    WindowManager.LayoutParams params = window.getAttributes();
    params.gravity = Gravity.TOP | Gravity.LEFT;
    params.x = 50;
    params.y = 200;
    params.width = 120;
    params.height = 80;
    window.setAttributes(params);
    dialog.show();
    ShadowLooper.idleMainLooper();
    retrieveWindows();

    List<AccessibilityWindowInfo> windows = automation.getWindows();
    assertEquals(1, windows.size());
    AccessibilityNodeInfo root = windows.get(0).getRoot();
    assertNotEquals("each window has an id of its own", before.getWindowId(), root.getWindowId());
    AccessibilityNodeInfo over = find(root, "over");
    assertNotNull(over);
    Rect inWindow = new Rect();
    windows.get(0).getBoundsInScreen(inWindow);
    Rect bounds = new Rect();
    over.getBoundsInScreen(bounds);
    assertEquals(new Rect(50, 200, 150, 240), bounds);
    assertTrue(inWindow + " holds " + bounds, inWindow.contains(bounds));
  }
}
