package ee.schimke.composeai.simulator.shadows;

import android.bluetooth.BluetoothSocket;
import java.io.IOException;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowBluetoothSocket;

/**
 * Robolectric's {@code BluetoothSocket} shadow, whose {@code close()} ends its streams as a
 * device's does: the peer's reader sees the end ({@code BluetoothSim} reports the {@code rfcomm}
 * socket closed) and a read the app has blocked returns -1 rather than waiting forever.
 * Robolectric's only marks the socket closed. Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(BluetoothSocket.class)
public class SimulatorShadowBluetoothSocket extends ShadowBluetoothSocket {

  @Implementation
  @Override
  protected void close() throws IOException {
    super.close();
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
