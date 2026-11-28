package ee.schimke.composeai.simulator.shadows.gms;

import android.app.Activity;
import android.content.Context;
import ee.schimke.composeai.simulator.gms.home.GmsHome;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.threadnetwork.ThreadNetwork} returning a simulated
 * {@code ThreadNetworkClient} backed by {@link GmsHome}.
 */
@Implements(className = ShadowThreadNetwork.THREAD_NETWORK, isInAndroidSdk = false)
public class ShadowThreadNetwork {

  public static final String THREAD_NETWORK = "com.google.android.gms.threadnetwork.ThreadNetwork";
  private static final String THREAD_NETWORK_CLIENT =
      "com.google.android.gms.threadnetwork.ThreadNetworkClient";

  @Implementation
  protected static @ClassName(THREAD_NETWORK_CLIENT) Object getClient(Activity activity) {
    ClassLoader loader =
        activity != null ? activity.getClassLoader() : ShadowThreadNetwork.class.getClassLoader();
    return GmsHome.getOrCreate().createThreadNetworkClient(loader);
  }

  @Implementation
  protected static @ClassName(THREAD_NETWORK_CLIENT) Object getClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowThreadNetwork.class.getClassLoader();
    return GmsHome.getOrCreate().createThreadNetworkClient(loader);
  }
}
