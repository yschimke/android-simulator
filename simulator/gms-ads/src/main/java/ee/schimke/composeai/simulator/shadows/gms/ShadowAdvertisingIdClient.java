package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.ads.GmsAds;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Play services {@code AdvertisingIdClient} shadow returning a deterministic Advertising ID (or
 * all-zeros when limit-ad-tracking is enabled) and respecting {@code PlayServices.status(0)}.
 */
@Implements(
    className = ShadowAdvertisingIdClient.ADVERTISING_ID_CLIENT,
    isInAndroidSdk = false)
public class ShadowAdvertisingIdClient {

  public static final String ADVERTISING_ID_CLIENT =
      "com.google.android.gms.ads.identifier.AdvertisingIdClient";
  private static final String INFO =
      "com.google.android.gms.ads.identifier.AdvertisingIdClient$Info";

  @Implementation
  protected static @ClassName(INFO) Object getAdvertisingIdInfo(Context context) throws Exception {
    return GmsAds.getOrCreate().getAdvertisingIdInfo(context);
  }
}
