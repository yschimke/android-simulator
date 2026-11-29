package ee.schimke.composeai.simulator.shadows;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import ee.schimke.composeai.simulator.BluetoothSim;
import java.io.IOException;
import java.util.UUID;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowBluetoothSocket;

/**
 * Robolectric's {@code BluetoothSocket} shadow, as an RFCOMM socket to a device the test plays:
 *
 * <ul>
 *   <li>{@code connect()} asks {@link BluetoothSim} whether the device takes the connection (it is
 *       connected and offers the service) and fails as a device's does when not; only a connected
 *       socket is the test's to answer, its bytes reported from then on;
 *   <li>{@code close()} ends its streams, so the peer's reader sees the end and a read the app has
 *       blocked returns -1. Robolectric's only marks the socket closed.
 * </ul>
 *
 * Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(BluetoothSocket.class)
public class SimulatorShadowBluetoothSocket extends ShadowBluetoothSocket {

  @RealObject private BluetoothSocket socket;
  private BluetoothDevice device;
  private UUID uuid;

  /** From {@code SimulatorShadowBluetoothDevice}: the device and service this socket is for. */
  public void target(BluetoothDevice device, UUID uuid) {
    this.device = device;
    this.uuid = uuid;
  }

  @Implementation
  @Override
  protected void connect() throws IOException {
    if (device != null && !BluetoothSim.rfcommAccepts(device, uuid)) {
      // What BluetoothSocket.connect() throws when the remote end does not answer.
      throw new IOException("read failed, socket might closed or timeout, read ret: -1");
    }
    super.connect();
    if (device != null) BluetoothSim.rfcommConnected(device, uuid, socket);
  }

  @Implementation
  @Override
  protected void close() throws IOException {
    super.close();
    endStreams();
  }

  /** Ends both directions: the app's reads return -1 and its writes fail. */
  public void endStreams() {
    try {
      getOutputStream().close();
    } catch (IOException | RuntimeException e) {
      // Already closed.
    }
    try {
      getInputStreamFeeder().close();
    } catch (IOException | RuntimeException e) {
      // Already closed.
    }
  }
}
