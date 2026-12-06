package ee.schimke.composeai.simulator.shadows;

import android.Manifest;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothProfile;
import android.content.pm.PackageManager;
import android.os.Build;
import ee.schimke.composeai.simulator.BluetoothSim;
import ee.schimke.composeai.simulator.Permissions;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowBluetoothAdapter;

/**
 * Robolectric's {@code BluetoothAdapter} shadow, whose {@code closeProfileProxy} for the A2DP and
 * HEADSET services {@link BluetoothSim} provides releases only the caller's handle, as on a device.
 * Robolectric's unregisters the profile service itself and tells every listener it disconnected,
 * so an app that closes its proxies and asks again (Cadence's refresh does) never found its
 * headphones again. Also enforces API 33 {@code enable()}/{@code disable()} refusal and API 34
 * {@code getProfileConnectionState()} {@code BLUETOOTH_CONNECT} permission checks. Added to the
 * shadow map by {@code SimulatorSandbox}.
 */
@Implements(BluetoothAdapter.class)
public class SimulatorShadowBluetoothAdapter extends ShadowBluetoothAdapter {

  @Implementation
  @Override
  protected boolean enable() {
    Application app = RuntimeEnvironment.getApplication();
    if (Build.VERSION.SDK_INT >= 33 && app != null && Permissions.targetSdk(app) >= 33) {
      return false;
    }
    return super.enable();
  }

  @Implementation
  @Override
  protected boolean disable() {
    Application app = RuntimeEnvironment.getApplication();
    if (Build.VERSION.SDK_INT >= 33 && app != null && Permissions.targetSdk(app) >= 33) {
      return false;
    }
    return super.disable();
  }

  @Implementation
  @Override
  protected int getProfileConnectionState(int profile) {
    Application app = RuntimeEnvironment.getApplication();
    if (Build.VERSION.SDK_INT >= 34 && app != null && Permissions.targetSdk(app) >= 34) {
      if (app.checkCallingOrSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
          != PackageManager.PERMISSION_GRANTED) {
        throw new SecurityException(
            "Need android.permission.BLUETOOTH_CONNECT permission for getProfileConnectionState");
      }
    }
    return super.getProfileConnectionState(profile);
  }

  @Implementation
  @Override
  protected void closeProfileProxy(int profile, BluetoothProfile proxy) {
    BluetoothSim sim = BluetoothSim.current();
    if (sim != null && sim.providesProxy(proxy)) return;
    super.closeProfileProxy(profile, proxy);
  }
}
