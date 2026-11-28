package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Intent;
import ee.schimke.composeai.simulator.gms.home.GmsHome;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.threadnetwork.ThreadNetworkCredentials} routing {@code
 * fromIntentSenderResultData} to {@link GmsHome}.
 */
@Implements(
    className = ShadowThreadNetworkCredentials.THREAD_NETWORK_CREDENTIALS,
    isInAndroidSdk = false)
public class ShadowThreadNetworkCredentials {

  public static final String THREAD_NETWORK_CREDENTIALS =
      "com.google.android.gms.threadnetwork.ThreadNetworkCredentials";

  @Implementation
  protected static @ClassName(THREAD_NETWORK_CREDENTIALS) Object fromIntentSenderResultData(
      Intent data) {
    ClassLoader loader = Thread.currentThread().getContextClassLoader();
    if (loader == null) {
      loader = ShadowThreadNetworkCredentials.class.getClassLoader();
    }
    return GmsHome.getOrCreate().fromThreadIntentSenderResultData(loader, data);
  }
}
