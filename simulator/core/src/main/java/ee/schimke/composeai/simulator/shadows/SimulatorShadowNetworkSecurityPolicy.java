package ee.schimke.composeai.simulator.shadows;

import android.security.NetworkSecurityPolicy;
import ee.schimke.composeai.simulator.net.CleartextGate;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * {@code NetworkSecurityPolicy} as the app's network security configuration answers it ({@code
 * NetworkSecurity}): Robolectric never installs one, so the framework's answer was always "permitted".
 * Libraries that ask before they send (OkHttp's and Cronet's Android paths, ExoPlayer, Ktor's
 * Android engine through {@code HttpURLConnection}) get the device's answer.
 */
@Implements(NetworkSecurityPolicy.class)
public class SimulatorShadowNetworkSecurityPolicy {

  @Implementation
  protected boolean isCleartextTrafficPermitted() {
    return CleartextGate.isCleartextTrafficPermitted();
  }

  @Implementation
  protected boolean isCleartextTrafficPermitted(String hostname) {
    return CleartextGate.isCleartextTrafficPermitted(hostname);
  }
}
