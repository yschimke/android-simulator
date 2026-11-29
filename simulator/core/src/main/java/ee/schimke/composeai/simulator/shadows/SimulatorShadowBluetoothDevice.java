package ee.schimke.composeai.simulator.shadows;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import ee.schimke.composeai.simulator.BluetoothSim;
import java.io.IOException;
import java.util.UUID;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBluetoothDevice;

/**
 * Robolectric's {@code BluetoothDevice} shadow, with RFCOMM sockets that reach a device the test
 * plays: each socket the app creates is a new one for its device and service, and its {@code
 * connect()} ({@link SimulatorShadowBluetoothSocket}) asks {@link BluetoothSim} whether the device
 * takes it, the bytes then reported as {@code rfcomm} events and answered with {@code bluetooth
 * rfcomm}. Added to the shadow map by {@code
 * SimulatorSandbox}.
 */
@Implements(BluetoothDevice.class)
public class SimulatorShadowBluetoothDevice extends ShadowBluetoothDevice {

  @RealObject private BluetoothDevice device;

  /**
   * A new socket each time, as a device makes one: Robolectric's returns one static socket for
   * every device and call, so once an app closed its first socket no later one could connect.
   */
  @Implementation
  @Override
  protected BluetoothSocket createRfcommSocketToServiceRecord(UUID uuid) throws IOException {
    checkConnectPermission();
    return socketTo(uuid);
  }

  /** Robolectric has none: a socket as above, unauthenticated, as a device creates it. */
  @Implementation
  protected BluetoothSocket createInsecureRfcommSocketToServiceRecord(UUID uuid) {
    checkConnectPermission();
    return socketTo(uuid);
  }

  /** A fresh socket for [uuid] on this device; whether it connects is decided at {@code connect()}. */
  private BluetoothSocket socketTo(UUID uuid) {
    BluetoothSocket socket = Shadow.newInstanceOf(BluetoothSocket.class);
    Object shadow = Shadow.extract(socket);
    if (shadow instanceof SimulatorShadowBluetoothSocket) {
      ((SimulatorShadowBluetoothSocket) shadow).target(device, uuid);
    }
    return socket;
  }

  /** {@code BLUETOOTH_CONNECT} on Android 12+ (or legacy {@code BLUETOOTH} for older targets). */
  private static void checkConnectPermission() {
    if (!BluetoothSim.mayConnect(RuntimeEnvironment.getApplication())) {
      throw new SecurityException(
          "Need android.permission.BLUETOOTH_CONNECT permission for "
              + "android.content.AttributionSource: createRfcommSocketToServiceRecord");
    }
  }
}
