package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.cast.GmsCast;
import ee.schimke.composeai.simulator.gms.cast.GmsCast.VirtualDevice;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.cast.CastDevice} resolving virtual receiver metadata
 * (friendly name, device ID, model name, version) from {@link GmsCast}.
 */
@Implements(className = ShadowCastDevice.CAST_DEVICE, isInAndroidSdk = false)
public class ShadowCastDevice {

  public static final String CAST_DEVICE = "com.google.android.gms.cast.CastDevice";

  @RealObject private Object realDevice;

  @Implementation
  protected String getDeviceId() {
    VirtualDevice dev = GmsCast.getOrCreate().deviceFor(realDevice);
    return dev != null ? dev.deviceId() : GmsCast.DEFAULT_DEVICE_ID;
  }

  @Implementation
  protected String getFriendlyName() {
    VirtualDevice dev = GmsCast.getOrCreate().deviceFor(realDevice);
    return dev != null ? dev.friendlyName() : GmsCast.DEFAULT_FRIENDLY_NAME;
  }

  @Implementation
  protected String getModelName() {
    VirtualDevice dev = GmsCast.getOrCreate().deviceFor(realDevice);
    return dev != null ? dev.modelName() : GmsCast.DEFAULT_MODEL_NAME;
  }

  @Implementation
  protected String getDeviceVersion() {
    VirtualDevice dev = GmsCast.getOrCreate().deviceFor(realDevice);
    return dev != null ? dev.deviceVersion() : GmsCast.DEFAULT_DEVICE_VERSION;
  }

  @Implementation
  protected boolean hasCapability(int capability) {
    return true;
  }
}
