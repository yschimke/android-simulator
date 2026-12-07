package ee.schimke.composeai.simulator.shadows;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import ee.schimke.composeai.simulator.Displays;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowViewRootImpl;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code ViewRootImpl}, with {@code ViewTreeObserver.registerFrameCommitCallback}
 * kept. The framework hands the callbacks registered since the last frame to the hardware
 * renderer, which calls back once that frame is committed; Robolectric's native renderer never
 * does (from API 36), so a wait on a commit, as screenshot code and tests do after a draw, never
 * ended. Here they are taken from the tree observer the same way and run on the main thread once
 * the frame being drawn is done. Added to the shadow map by name, by {@code SimulatorSandbox}.
 *
 * <p>A window added to a display with no touchscreen (the glasses', a TV's) starts out of touch
 * mode: its first traversal then gives the window's default view focus, so a Glimmer card is
 * focused (and shows its focused border and ambient highlight) before any touchpad stroke, and a
 * TV app's first item before any D-pad press.
 */
@Implements(className = "android.view.ViewRootImpl", isInAndroidSdk = false)
public class SimulatorShadowViewRootImpl extends ShadowViewRootImpl {

  @Implementation(minSdk = Build.VERSION_CODES.R)
  protected void setView(
      View view, WindowManager.LayoutParams attrs, View panelParentView, int userId) {
    Object root = ReflectionHelpers.getField(this, "realObject");
    Shadow.directlyOn(
        root,
        "android.view.ViewRootImpl",
        "setView",
        ClassParameter.from(View.class, view),
        ClassParameter.from(WindowManager.LayoutParams.class, attrs),
        ClassParameter.from(View.class, panelParentView),
        ClassParameter.from(int.class, userId));
    Display display = ReflectionHelpers.getField(root, "mDisplay");
    if (display != null && Displays.untouched(display.getDisplayId())) {
      // The window manager answers an add with the display's touch mode, which the first
      // traversal applies; a display with no touchscreen is not in touch mode.
      ReflectionHelpers.setField(root, "mAddedTouchMode", false);
    }
  }

  @Implementation
  protected void addFrameCommitCallbackIfNeeded() {
    // Through reflection: ViewRootImpl is hidden, outside the android.jar this compiles against.
    Object root = ReflectionHelpers.getField(this, "realObject");
    Object attachInfo = ReflectionHelpers.getField(root, "mAttachInfo");
    Object observer = ReflectionHelpers.getField(attachInfo, "mTreeObserver");
    List<Runnable> callbacks =
        ReflectionHelpers.callInstanceMethod(observer, "captureFrameCommitCallbacks");
    if (callbacks == null || callbacks.isEmpty()) return;
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              for (Runnable callback : callbacks) callback.run();
            });
  }
}
