package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.location.Location;
import android.location.LocationManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = {SimulatorShadowLocationManager.class})
public class SimulatorShadowLocationManagerTest {

  private final LocationManager manager =
      RuntimeEnvironment.getApplication().getSystemService(LocationManager.class);

  private static Location at(String provider, double lat, double lng) {
    Location location = new Location(provider);
    location.setLatitude(lat);
    location.setLongitude(lng);
    location.setAccuracy(3);
    location.setTime(System.currentTimeMillis());
    location.setElapsedRealtimeNanos(android.os.SystemClock.elapsedRealtimeNanos());
    return location;
  }

  @Test
  public void aMockGpsFixIsTheDevicesLocation() {
    manager.setTestProviderLocation(
        LocationManager.GPS_PROVIDER, at(LocationManager.GPS_PROVIDER, 52.37, 4.89));
    for (String provider : new String[] {LocationManager.GPS_PROVIDER, "fused"}) {
      Location last = manager.getLastKnownLocation(provider);
      assertEquals(provider, last.getProvider());
      assertEquals(52.37, last.getLatitude(), 0);
      assertEquals(4.89, last.getLongitude(), 0);
    }
  }

  @Test
  public void aMockNetworkFixStaysTheNetworks() {
    manager.setTestProviderLocation(
        LocationManager.NETWORK_PROVIDER, at(LocationManager.NETWORK_PROVIDER, 1, 2));
    assertEquals(
        1, manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER).getLatitude(), 0);
    assertNull(manager.getLastKnownLocation(LocationManager.GPS_PROVIDER));
  }
}
