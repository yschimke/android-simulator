package ee.schimke.composeai.simulator.shadows;

import android.graphics.Canvas;
import android.graphics.drawable.VectorDrawable;
import ee.schimke.composeai.simulator.DisplayListCanvas;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowNativeVectorDrawable;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's native {@code VectorDrawable}, drawn into a display list ({@link
 * DisplayListCanvas}) as its pixels.
 *
 * <p>{@code VectorDrawable.draw} hands its tree straight to native code with the canvas's native
 * pointer ({@code nDraw}), past every Java draw method, so on a recording canvas its pixels went
 * into the bitmap that only keeps the recorder's clip state, and the display list had nothing where
 * the icon was: a notification's small icon and expand chevron, tinted or not. On a recording canvas
 * the drawable is drawn as a raster instead ({@link DisplayListCanvas#drawPixels}), with its tint,
 * alpha and mirroring as it draws them; any other canvas draws it as before.
 *
 * <p>Added to the shadow map by {@code SimulatorSandbox}, in place of the {@link
 * ShadowNativeVectorDrawable} Robolectric's picker chooses in native graphics mode.
 */
@Implements(
    value = VectorDrawable.class,
    minSdk = 26,
    isInAndroidSdk = false,
    callNativeMethodsByDefault = true)
public class SimulatorShadowVectorDrawable extends ShadowNativeVectorDrawable {

  @RealObject private VectorDrawable drawable;

  @Implementation
  protected void draw(Canvas canvas) {
    if (canvas instanceof DisplayListCanvas recorder) {
      recorder.drawPixels(this::drawDirectly);
    } else {
      drawDirectly(canvas);
    }
  }

  /** The platform's own {@code draw}. */
  private void drawDirectly(Canvas canvas) {
    Shadow.directlyOn(
        drawable, VectorDrawable.class, "draw", ClassParameter.from(Canvas.class, canvas));
  }
}
