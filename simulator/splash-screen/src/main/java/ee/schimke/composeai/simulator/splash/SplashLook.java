package ee.schimke.composeai.simulator.splash;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import org.json.JSONObject;

/**
 * What a splash screen shows, read from the launched activity's theme as the system reads its
 * manifest theme for the starting window: {@code windowSplashScreenBackground} (else the window
 * background's color, else {@code colorBackground}, else white), {@code
 * windowSplashScreenAnimatedIcon} (else the activity's icon), {@code
 * windowSplashScreenIconBackgroundColor} and {@code windowSplashScreenBrandingImage}.
 *
 * <p>Read in {@code onActivityPreCreated}: the theme is the manifest's then, before an app's
 * {@code installSplashScreen()} swaps in its {@code postSplashScreenTheme}.
 */
final class SplashLook {
  final int background;
  final Drawable icon;

  /** An adaptive icon's background layer, drawn under [icon] on the grid, or null. */
  final Drawable iconLayer;

  /** Whether [icon] is a 108-unit layer drawn across the grid and masked, or a legacy icon. */
  final boolean onGrid;

  /** The circle behind the icon, or transparent for none. */
  final int iconBackground;

  final Drawable branding;
  final boolean translucent;
  final boolean noDisplay;

  private SplashLook(
      int background,
      Drawable icon,
      Drawable iconLayer,
      boolean onGrid,
      int iconBackground,
      Drawable branding,
      boolean translucent,
      boolean noDisplay) {
    this.background = background;
    this.icon = icon;
    this.iconLayer = iconLayer;
    this.onGrid = onGrid;
    this.iconBackground = iconBackground;
    this.branding = branding;
    this.translucent = translucent;
    this.noDisplay = noDisplay;
  }

  /** Whether the icon sits on a background (a color, or its own layer): the smaller grid. */
  boolean hasIconBackground() {
    return SplashSpec.isSet(iconBackground) || iconLayer != null;
  }

  JSONObject describe() {
    JSONObject json = new JSONObject();
    try {
      json.put("background", String.format("#%08X", background));
      json.put("icon", icon == null ? JSONObject.NULL : icon.getClass().getSimpleName());
      if (hasIconBackground()) {
        json.put("iconBackground", String.format("#%08X", iconBackground));
      }
      json.put("branding", branding != null);
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
    return json;
  }

  static SplashLook of(Activity activity) {
    Resources.Theme theme = activity.getTheme();
    int splashBackground = color(theme, android.R.attr.windowSplashScreenBackground);
    Drawable animatedIcon = drawable(theme, android.R.attr.windowSplashScreenAnimatedIcon);
    int iconBackground = color(theme, android.R.attr.windowSplashScreenIconBackgroundColor);
    Drawable branding = drawable(theme, android.R.attr.windowSplashScreenBrandingImage);
    boolean translucent = bool(theme, android.R.attr.windowIsTranslucent);
    boolean noDisplay = bool(theme, android.R.attr.windowNoDisplay);

    int background = splashBackground;
    if (!SplashSpec.isSet(background)) {
      Drawable window = drawable(theme, android.R.attr.windowBackground);
      background = window instanceof ColorDrawable c ? c.getColor() : 0;
    }
    if (!SplashSpec.isSet(background)) background = color(theme, android.R.attr.colorBackground);
    if (!SplashSpec.isSet(background)) background = Color.WHITE;
    background |= 0xff000000;

    Drawable icon;
    Drawable iconLayer = null;
    boolean onGrid;
    if (animatedIcon != null) {
      icon = animatedIcon;
      onGrid = true;
    } else {
      Drawable launcher = activityIcon(activity);
      if (launcher instanceof AdaptiveIconDrawable adaptive && adaptive.getForeground() != null) {
        Drawable layer = adaptive.getBackground();
        boolean blends =
            layer == null
                || (layer instanceof ColorDrawable c && SplashSpec.similar(c.getColor(), background));
        icon = adaptive.getForeground();
        onGrid = true;
        // Its foreground alone on the icon background or straight on the splash; else both
        // layers, masked to the circle as the platform masks it rather than to the launcher shape.
        if (!SplashSpec.isSet(iconBackground) && !blends) iconLayer = layer;
      } else {
        icon = launcher;
        onGrid = false;
      }
    }
    return new SplashLook(
        background, icon, iconLayer, onGrid, iconBackground, branding, translucent, noDisplay);
  }

  /** The icon the launcher shows for this launch: its alias's when started by one. */
  private static Drawable activityIcon(Activity activity) {
    PackageManager pm = activity.getPackageManager();
    Intent intent = activity.getIntent();
    ComponentName launched = intent != null ? intent.getComponent() : null;
    for (ComponentName name : new ComponentName[] {launched, activity.getComponentName()}) {
      if (name == null) continue;
      try {
        ActivityInfo info = pm.getActivityInfo(name, 0);
        Drawable icon = info.loadIcon(pm);
        if (icon != null) return icon;
      } catch (PackageManager.NameNotFoundException | RuntimeException e) {
        // Next candidate.
      }
    }
    try {
      return activity.getApplicationInfo().loadIcon(pm);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static int color(Resources.Theme theme, int attr) {
    TypedArray a = theme.obtainStyledAttributes(new int[] {attr});
    try {
      return a.getColor(0, Color.TRANSPARENT);
    } catch (RuntimeException e) {
      return Color.TRANSPARENT;
    } finally {
      a.recycle();
    }
  }

  private static Drawable drawable(Resources.Theme theme, int attr) {
    TypedArray a = theme.obtainStyledAttributes(new int[] {attr});
    try {
      return a.getDrawable(0);
    } catch (RuntimeException e) {
      return null;
    } finally {
      a.recycle();
    }
  }

  private static boolean bool(Resources.Theme theme, int attr) {
    TypedArray a = theme.obtainStyledAttributes(new int[] {attr});
    try {
      return a.getBoolean(0, false);
    } finally {
      a.recycle();
    }
  }
}
