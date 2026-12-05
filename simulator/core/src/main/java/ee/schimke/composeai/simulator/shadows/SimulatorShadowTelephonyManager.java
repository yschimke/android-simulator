package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.NetworkSim;
import android.os.Build;
import android.telephony.ServiceState;
import android.telephony.TelephonyManager;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowTelephonyManager;

/**
 * Robolectric's {@code TelephonyManager} shadow, answering the mobile network's type, data state
 * and service state from {@link NetworkSim} for every instance (Robolectric keeps them per
 * instance). The permission checks stay Robolectric's. Added to the shadow map by {@link
 * SimulatorSandbox}.
 */
@Implements(TelephonyManager.class)
public class SimulatorShadowTelephonyManager extends ShadowTelephonyManager {

  @Implementation(minSdk = Build.VERSION_CODES.N)
  @Override
  protected int getDataNetworkType() {
    super.getDataNetworkType();
    return NetworkSim.get().dataNetworkType();
  }

  @Implementation
  @Override
  protected int getNetworkType() {
    return NetworkSim.get().radioNetworkType();
  }

  @Implementation(minSdk = Build.VERSION_CODES.N)
  @Override
  protected int getVoiceNetworkType() {
    super.getVoiceNetworkType();
    return NetworkSim.get().radioNetworkType();
  }

  @Implementation
  @Override
  protected int getDataState() {
    return NetworkSim.get().dataState();
  }

  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected ServiceState getServiceState() {
    ServiceState state = new ServiceState();
    state.setState(NetworkSim.get().serviceState());
    return state;
  }

  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected boolean isDataEnabled() {
    super.isDataEnabled();
    return NetworkSim.get().model.data;
  }

  @Implementation
  @Override
  protected String getDeviceId() {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "TelephonyManager.getDeviceId", "device_id", "Device or other IDs", null);
    return super.getDeviceId();
  }

  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected String getImei() {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "TelephonyManager.getImei", "device_id", "Device or other IDs", null);
    return super.getImei();
  }

  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected String getMeid() {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "TelephonyManager.getMeid", "device_id", "Device or other IDs", null);
    return super.getMeid();
  }

  @Implementation
  @Override
  protected String getSubscriberId() {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "TelephonyManager.getSubscriberId", "device_id", "Device or other IDs", null);
    return super.getSubscriberId();
  }

  @Implementation
  @Override
  protected String getLine1Number() {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "TelephonyManager.getLine1Number", "phone_number", "Personal info", null);
    return super.getLine1Number();
  }
}
