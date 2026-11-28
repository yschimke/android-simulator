package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import android.view.Menu;
import android.view.MenuItem;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.cast.framework.CastButtonFactory} making media route
 * button and menu item setup a safe no-op so Cast UI initialization never crashes.
 */
@Implements(className = ShadowCastButtonFactory.CAST_BUTTON_FACTORY, isInAndroidSdk = false)
public class ShadowCastButtonFactory {

  public static final String CAST_BUTTON_FACTORY =
      "com.google.android.gms.cast.framework.CastButtonFactory";
  private static final String MEDIA_ROUTE_BUTTON = "androidx.mediarouter.app.MediaRouteButton";

  @Implementation
  protected static MenuItem setUpMediaRouteButton(
      Context applicationContext, Menu menu, int menuResourceId) {
    return menu != null ? menu.findItem(menuResourceId) : null;
  }

  @Implementation
  protected static void setUpMediaRouteButton(
      Context applicationContext, @ClassName(MEDIA_ROUTE_BUTTON) Object button) {
    // Safe no-op in simulator.
  }
}
