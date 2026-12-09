package ee.schimke.composeai.simulator.shadows;

import android.view.Choreographer;
import android.view.View;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowNativeRenderNodeAnimator;
import org.robolectric.util.ReflectionHelpers;

/**
 * A {@code RenderNodeAnimator} (a ripple's spread and fade, a circular reveal, a property animated
 * on the render thread) runs to its end. On a device the render thread draws a frame each vsync for
 * as long as one runs, then tells the animator it finished. Robolectric's native renderer draws only
 * when the main thread does, so once nothing else asked for a frame the animation stopped where it
 * was: a button tapped kept its ripple, part faded, for good, and every later frame drew it. Here,
 * while one runs, each frame invalidates the windows, as the render thread's vsync would draw them;
 * the animator moves on with each and ends as on a device. Robolectric's native animator otherwise,
 * whose native calls it keeps. Added to the shadow map by name, by {@code SimulatorSandbox}.
 */
@Implements(
    className = "android.graphics.animation.RenderNodeAnimator",
    isInAndroidSdk = false,
    callNativeMethodsByDefault = true)
public class SimulatorShadowRenderNodeAnimator extends ShadowNativeRenderNodeAnimator {
  private static final String CLASS = "android.graphics.animation.RenderNodeAnimator";

  /** The animators running, all on the main thread; weak, so one dropped unfinished goes. */
  private static final Set<Object> running = Collections.newSetFromMap(new WeakHashMap<>());

  private static boolean framing;

  @RealObject private Object realObject;

  @Implementation
  protected void moveToRunningState() {
    Shadow.directlyOn(realObject, CLASS, "moveToRunningState");
    running.add(realObject);
    if (!framing) {
      framing = true;
      Choreographer.getInstance().postFrameCallback(SimulatorShadowRenderNodeAnimator::frame);
    }
  }

  /** How many animators are running: for tests. */
  public static int runningCount() {
    running.removeIf(a -> !(boolean) ReflectionHelpers.callInstanceMethod(a, "isRunning"));
    return running.size();
  }

  private static void frame(long frameTimeNanos) {
    if (runningCount() == 0) {
      framing = false;
      return;
    }
    for (View root : windowRoots()) root.invalidate();
    Choreographer.getInstance().postFrameCallback(SimulatorShadowRenderNodeAnimator::frame);
  }

  private static List<View> windowRoots() {
    List<View> roots = new ArrayList<>();
    try {
      Object global =
          ReflectionHelpers.callStaticMethod(
              Class.forName(
                  "android.view.WindowManagerGlobal",
                  true,
                  SimulatorShadowRenderNodeAnimator.class.getClassLoader()),
              "getInstance");
      List<?> views = ReflectionHelpers.getField(global, "mViews");
      for (Object view : views) if (view instanceof View v) roots.add(v);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
    return roots;
  }
}
