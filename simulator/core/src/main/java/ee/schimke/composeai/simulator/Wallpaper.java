package ee.schimke.composeai.simulator;

import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.WindowManager;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowWallpaperManager;

/**
 * The phone's wallpaper: the home screen's background ({@code PhoneHome}), and what a window that
 * asks for it ({@code android:windowShowWallpaper}, {@link
 * WindowManager.LayoutParams#FLAG_SHOW_WALLPAPER}) shows through, as a launcher's translucent window
 * does. The image set with {@code WallpaperManager.setBitmap} when there is one, else the simulator's
 * own gradient.
 */
public final class Wallpaper {

  private Wallpaper() {}

  /** The wallpaper as a drawable, to lay out at the display's size. */
  public static Drawable drawable(Context context) {
    Bitmap set = setBitmap(context);
    if (set != null) return new BitmapDrawable(context.getResources(), set);
    return new GradientDrawable(
        GradientDrawable.Orientation.TL_BR, new int[] {0xFF1A2A6C, 0xFF2E6F8E, 0xFF5FA8A0});
  }

  /** Whether a window with [params] shows the wallpaper behind it. */
  static boolean shownBehind(WindowManager.LayoutParams params) {
    return params != null && (params.flags & WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER) != 0;
  }

  /** Draws the wallpaper over the whole of [canvas], [width] by [height]. */
  static void draw(Context context, Canvas canvas, int width, int height) {
    Drawable wallpaper = drawable(context);
    if (wallpaper instanceof BitmapDrawable bitmap) {
      // As a launcher centres and crops it: filling the screen, its aspect kept.
      Bitmap image = bitmap.getBitmap();
      float scale =
          Math.max((float) width / image.getWidth(), (float) height / image.getHeight());
      int w = Math.round(image.getWidth() * scale);
      int h = Math.round(image.getHeight() * scale);
      int left = (width - w) / 2;
      int top = (height - h) / 2;
      canvas.drawBitmap(image, null, new Rect(left, top, left + w, top + h), null);
      return;
    }
    wallpaper.setBounds(0, 0, width, height);
    wallpaper.draw(canvas);
  }

  private static Bitmap setBitmap(Context context) {
    try {
      WallpaperManager manager = WallpaperManager.getInstance(context);
      if (manager == null) return null;
      ShadowWallpaperManager shadow = Shadow.extract(manager);
      return shadow.getBitmap(WallpaperManager.FLAG_SYSTEM);
    } catch (RuntimeException e) {
      return null;
    }
  }
}
