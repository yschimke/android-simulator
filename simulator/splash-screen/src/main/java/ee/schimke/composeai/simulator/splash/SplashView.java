package ee.schimke.composeai.simulator.splash;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * The splash screen's content, as the platform's {@code SplashScreenView} lays it out: a solid
 * background, the icon centred on it and an optional branding image at the bottom. What to draw
 * is resolved from the activity's theme by {@link SplashLook}.
 */
final class SplashView extends View {
  private final SplashLook look;
  private final Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path mask = new Path();

  SplashView(Context context, SplashLook look) {
    super(context);
    this.look = look;
    circle.setColor(look.iconBackground);
    if (look.icon != null) look.icon.setCallback(this);
    if (look.iconLayer != null) look.iconLayer.setCallback(this);
    if (look.branding != null) look.branding.setCallback(this);
    setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
  }

  SplashLook look() {
    return look;
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    // An animated icon plays while the splash is up, as windowSplashScreenAnimatedIcon does.
    if (look.icon instanceof Animatable animatable) {
      try {
        animatable.start();
      } catch (RuntimeException e) {
        // Shown still: its first frame.
      }
    }
  }

  @Override
  protected void onDetachedFromWindow() {
    if (look.icon instanceof Animatable animatable) {
      try {
        animatable.stop();
      } catch (RuntimeException e) {
        // Nothing to stop.
      }
    }
    super.onDetachedFromWindow();
  }

  @Override
  protected boolean verifyDrawable(Drawable who) {
    return who == look.icon
        || who == look.iconLayer
        || who == look.branding
        || super.verifyDrawable(who);
  }

  @Override
  protected void onDraw(Canvas canvas) {
    canvas.drawColor(look.background);
    float density = getResources().getDisplayMetrics().density;
    int cx = getWidth() / 2;
    int cy = getHeight() / 2;
    int grid = SplashSpec.iconGridPx(density, look.hasIconBackground());
    int diameter = SplashSpec.maskDiameterPx(grid);
    if (look.hasIconBackground()) canvas.drawCircle(cx, cy, diameter / 2f, circle);
    if (look.icon != null) {
      int save = canvas.save();
      if (look.onGrid) {
        // An adaptive icon's layers or an animated icon: 108 units across the grid, 72 shown.
        mask.reset();
        mask.addCircle(cx, cy, diameter / 2f, Path.Direction.CW);
        canvas.clipPath(mask);
        Rect bounds = centred(cx, cy, grid, grid);
        if (look.iconLayer != null) {
          look.iconLayer.setBounds(bounds);
          look.iconLayer.draw(canvas);
        }
        look.icon.setBounds(bounds);
      } else {
        // A legacy icon fills the circle.
        look.icon.setBounds(centred(cx, cy, diameter, diameter));
      }
      look.icon.draw(canvas);
      canvas.restoreToCount(save);
    }
    if (look.branding != null) {
      int maxW = Math.round(SplashSpec.BRANDING_WIDTH_DP * density);
      int maxH = Math.round(SplashSpec.BRANDING_HEIGHT_DP * density);
      int w = look.branding.getIntrinsicWidth();
      int h = look.branding.getIntrinsicHeight();
      if (w <= 0 || h <= 0) {
        w = maxW;
        h = maxH;
      } else {
        float scale = Math.min((float) maxW / w, (float) maxH / h);
        w = Math.round(w * scale);
        h = Math.round(h * scale);
      }
      int bottom = getHeight() - Math.round(SplashSpec.BRANDING_BOTTOM_MARGIN_DP * density);
      int top = bottom - maxH + (maxH - h) / 2;
      look.branding.setBounds(cx - w / 2, top, cx - w / 2 + w, top + h);
      look.branding.draw(canvas);
    }
  }

  private static Rect centred(int cx, int cy, int w, int h) {
    return new Rect(cx - w / 2, cy - h / 2, cx - w / 2 + w, cy - h / 2 + h);
  }
}
