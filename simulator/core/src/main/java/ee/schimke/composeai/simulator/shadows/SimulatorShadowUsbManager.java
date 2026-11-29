package ee.schimke.composeai.simulator.shadows;

import android.app.PendingIntent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import ee.schimke.composeai.simulator.UsbSim;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowUsbManager;

/**
 * Robolectric's {@code UsbManager} shadow, with {@code requestPermission} as the system's
 * permission dialog: {@link UsbSim} answers it by its policy and sends the app's {@code
 * PendingIntent} with {@code EXTRA_PERMISSION_GRANTED}. Robolectric's own would call a USB service
 * it does not have. Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(UsbManager.class)
public class SimulatorShadowUsbManager extends ShadowUsbManager {

  @Implementation
  protected void requestPermission(UsbDevice device, PendingIntent pi) {
    UsbSim usb = UsbSim.current();
    if (usb != null) usb.requestPermission(device, pi);
  }
}
