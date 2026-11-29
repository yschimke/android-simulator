package ee.schimke.composeai.simulator.shadows;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothProfile;
import ee.schimke.composeai.simulator.BluetoothSim;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowBluetoothAdapter;

/**
 * Robolectric's {@code BluetoothAdapter} shadow, whose {@code closeProfileProxy} for the A2DP and
 * HEADSET services {@link BluetoothSim} provides releases only the caller's handle, as on a device.
 * Robolectric's unregisters the profile service itself and tells every listener it disconnected,
 * so an app that closes its proxies and asks again (Cadence's refresh does) never found its
 * headphones again. Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(BluetoothAdapter.class)
public class SimulatorShadowBluetoothAdapter extends ShadowBluetoothAdapter {

  @Implementation
  @Override
  protected void closeProfileProxy(int profile, BluetoothProfile proxy) {
    BluetoothSim sim = BluetoothSim.current();
    if (sim != null && sim.providesProxy(proxy)) return;
    super.closeProfileProxy(profile, proxy);
  }
}
