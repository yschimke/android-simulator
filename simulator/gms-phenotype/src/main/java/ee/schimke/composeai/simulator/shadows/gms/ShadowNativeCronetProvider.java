package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.phenotype.CronetFallbackState;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code org.chromium.net.impl.NativeCronetProvider} (opt-in via {@code --enable-plugin
 * cronet-fallback}). Reporting {@code isEnabled() == false} lets {@code CronetProvider} fall back
 * to {@code JavaCronetProvider}.
 */
@Implements(className = ShadowNativeCronetProvider.TARGET_CLASS, isInAndroidSdk = false)
public class ShadowNativeCronetProvider {

  public static final String TARGET_CLASS = "org.chromium.net.impl.NativeCronetProvider";

  @Implementation
  protected boolean isEnabled() {
    CronetFallbackState.recordNativeSuppressed(TARGET_CLASS);
    return false;
  }
}
