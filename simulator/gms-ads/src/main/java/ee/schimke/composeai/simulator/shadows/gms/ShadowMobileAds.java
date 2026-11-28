package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.ads.GmsAds;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Play services {@code MobileAds} shadow completing SDK initialization immediately on the main
 * thread without network calls.
 */
@Implements(className = ShadowMobileAds.MOBILE_ADS, isInAndroidSdk = false)
public class ShadowMobileAds {

  public static final String MOBILE_ADS = "com.google.android.gms.ads.MobileAds";
  private static final String INIT_LISTENER =
      "com.google.android.gms.ads.initialization.OnInitializationCompleteListener";
  private static final String INIT_STATUS =
      "com.google.android.gms.ads.initialization.InitializationStatus";

  @Implementation
  protected static void initialize(Context context) {
    GmsAds.getOrCreate().initialize(context, null);
  }

  @Implementation
  protected static void initialize(Context context, @ClassName(INIT_LISTENER) Object listener) {
    GmsAds.getOrCreate().initialize(context, listener);
  }

  @Implementation
  protected static @ClassName(INIT_STATUS) Object getInitializationStatus() {
    return GmsAds.getOrCreate().getInitializationStatus();
  }
}
