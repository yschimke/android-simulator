package ee.schimke.composeai.simulator.shadows.gms;

import android.app.Activity;
import android.content.Context;
import ee.schimke.composeai.simulator.gms.nearby.GmsNearby;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.nearby.Nearby} returning a simulated {@code
 * ConnectionsClient} backed by {@link GmsNearby}.
 */
@Implements(className = ShadowNearby.NEARBY, isInAndroidSdk = false)
public class ShadowNearby {

  public static final String NEARBY = "com.google.android.gms.nearby.Nearby";
  private static final String CONNECTIONS_CLIENT =
      "com.google.android.gms.nearby.connection.ConnectionsClient";

  @Implementation
  protected static @ClassName(CONNECTIONS_CLIENT) Object getConnectionsClient(Activity activity) {
    ClassLoader loader =
        activity != null ? activity.getClassLoader() : ShadowNearby.class.getClassLoader();
    return GmsNearby.getOrCreate().createConnectionsClient(loader);
  }

  @Implementation
  protected static @ClassName(CONNECTIONS_CLIENT) Object getConnectionsClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowNearby.class.getClassLoader();
    return GmsNearby.getOrCreate().createConnectionsClient(loader);
  }
}
