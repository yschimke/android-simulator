package ee.schimke.composeai.simulator;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;

/**
 * The pictures and colours of a Car App Library template: {@code CarIcon} and {@code CarColor}, read
 * from the app's own classes by reflection as {@link CarHostActivity} reads the rest of a template.
 */
final class CarIconImages {
  // CarIcon.TYPE_*
  private static final int CUSTOM = 1;
  private static final int ALERT = 4;
  private static final int APP_ICON = 5;
  private static final int ERROR = 6;
  private static final int PAN = 7;
  private static final int COMPOSE_MESSAGE = 8;
  private static final int MEDIA_PLAYBACK = 9;

  private CarIconImages() {}

  /**
   * [carIcon] as a host draws it: the app's own picture, tinted when it asks for a tint, or one of
   * the standard ones, in [color]. Null when there is no icon, or it can't be loaded (said on
   * stderr). [primary] is what {@code CarColor.PRIMARY} stands for.
   */
  static Drawable drawable(Context context, Object carIcon, int color, int primary) {
    if (carIcon == null) return null;
    Object type = CarValues.get(carIcon, "getType");
    int kind = type instanceof Integer ? (Integer) type : CUSTOM;
    Drawable drawable;
    try {
      switch (kind) {
        case CUSTOM:
          Object icon = CarValues.get(carIcon, "getIcon");
          if (icon == null) return null;
          // IconCompat.loadDrawable, with the app's resources rather than this activity's theme.
          drawable =
              (Drawable)
                  icon.getClass()
                      .getMethod("loadDrawable", Context.class)
                      .invoke(icon, context.getApplicationContext());
          break;
        case APP_ICON:
          return appIcon(context);
        case ALERT:
        case ERROR:
          drawable = context.getDrawable(android.R.drawable.ic_dialog_alert);
          break;
        case PAN:
          drawable = context.getDrawable(android.R.drawable.ic_menu_mylocation);
          break;
        case COMPOSE_MESSAGE:
          drawable = context.getDrawable(android.R.drawable.ic_menu_edit);
          break;
        case MEDIA_PLAYBACK:
          drawable = context.getDrawable(android.R.drawable.ic_media_play);
          break;
        default:
          return null;
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      System.err.println("car: an icon could not be loaded: " + cause);
      return null;
    }
    if (drawable == null) return null;
    Object tint = CarValues.get(carIcon, "getTint");
    if (kind == CUSTOM && tint == null) return drawable;
    drawable = drawable.mutate();
    drawable.setTint(CarValues.color(tint, color, primary));
    return drawable;
  }

  static Drawable appIcon(Context context) {
    return context.getApplicationInfo().loadIcon(context.getPackageManager());
  }

  /** The resource name of [carIcon]'s own picture ("ic_mic"), or null when it isn't a resource. */
  static String name(Context context, Object carIcon) {
    Object id = CarValues.get(CarValues.get(carIcon, "getIcon"), "getResId");
    if (!(id instanceof Integer) || (Integer) id == 0) return null;
    try {
      return context.getResources().getResourceEntryName((Integer) id);
    } catch (Resources.NotFoundException e) {
      return null;
    }
  }
}
