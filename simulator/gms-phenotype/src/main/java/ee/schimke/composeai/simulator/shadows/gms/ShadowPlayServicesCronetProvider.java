package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.phenotype.CronetFallbackState;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.net.PlayServicesCronetProvider} (opt-in via {@code
 * --enable-plugin cronet-fallback}). Reporting {@code isEnabled() == false} steers Cronet to its
 * pure-Java provider.
 */
@Implements(className = ShadowPlayServicesCronetProvider.TARGET_CLASS, isInAndroidSdk = false)
public class ShadowPlayServicesCronetProvider {

  public static final String TARGET_CLASS = "com.google.android.gms.net.PlayServicesCronetProvider";

  @Implementation
  protected boolean isEnabled() {
    CronetFallbackState.recordPlayServicesSuppressed(TARGET_CLASS);
    return false;
  }
}
