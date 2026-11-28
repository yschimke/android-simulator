package ee.schimke.composeai.simulator.shadows.play;

import android.content.Context;
import ee.schimke.composeai.simulator.play.core.PlayCore;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.play.core.appupdate.AppUpdateManagerFactory} returning a
 * simulated {@code AppUpdateManager} backed by {@link PlayCore}.
 */
@Implements(className = ShadowAppUpdateManagerFactory.FACTORY, isInAndroidSdk = false)
public class ShadowAppUpdateManagerFactory {

  public static final String FACTORY =
      "com.google.android.play.core.appupdate.AppUpdateManagerFactory";
  private static final String MANAGER =
      "com.google.android.play.core.appupdate.AppUpdateManager";

  @Implementation
  protected static @ClassName(MANAGER) Object create(Context context) {
    ClassLoader loader =
        context != null
            ? context.getClassLoader()
            : ShadowAppUpdateManagerFactory.class.getClassLoader();
    return PlayCore.getOrCreate().createAppUpdateManager(loader);
  }
}
