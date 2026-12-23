package ee.schimke.composeai.simulator.shadows;

import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Looper;
import ee.schimke.composeai.simulator.SimulatorHooks;
import ee.schimke.composeai.simulator.privacy.PrivacyAudit;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLocationManager;

/**
 * Robolectric's {@code LocationManager} shadow, reporting location reads to {@link PrivacyAudit}
 * when privacy auditing is active. Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(LocationManager.class)
public class SimulatorShadowLocationManager extends ShadowLocationManager {

  @Implementation
  @Override
  protected Location getLastKnownLocation(String provider) {
    PrivacyAudit.recordAccess(
        "LocationManager.getLastKnownLocation", "location", "Location", provider);
    return super.getLastKnownLocation(provider);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      String provider, long minTime, float minDistance, LocationListener listener) {
    PrivacyAudit.recordAccess(
        "LocationManager.requestLocationUpdates", "location", "Location", provider);
    super.requestLocationUpdates(provider, minTime, minDistance, listener);
  }

  @Implementation
  @Override
  protected void requestLocationUpdates(
      String provider, long minTime, float minDistance, LocationListener listener, Looper looper) {
    PrivacyAudit.recordAccess(
        "LocationManager.requestLocationUpdates", "location", "Location", provider);
    super.requestLocationUpdates(provider, minTime, minDistance, listener, looper);
  }

  /**
   * A mock location, which tests and the tools that drive them set: the provider's fix from then
   * on, where Robolectric drops it. The GPS provider's is the fused one's too, the platform's and
   * Play services', as on a device whose only source it is.
   */
  @Implementation
  protected void setTestProviderLocation(String provider, Location location) {
    fix(provider, location);
    if (!LocationManager.GPS_PROVIDER.equals(provider)) return;
    Location fused = new Location(location);
    fused.setProvider("fused");
    fix("fused", fused);
    SimulatorHooks.notifyLocation(fused);
  }

  private void fix(String provider, Location location) {
    setProviderEnabled(provider, true);
    simulateLocation(provider, location);
  }
}
