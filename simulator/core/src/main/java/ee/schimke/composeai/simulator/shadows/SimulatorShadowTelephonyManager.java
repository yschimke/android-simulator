package ee.schimke.composeai.simulator.shadows;

import android.content.Context;
import android.os.Build;
import android.telephony.ServiceState;
import android.telephony.TelephonyManager;
import ee.schimke.composeai.simulator.NetworkSim;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowTelephonyManager;

/**
 * Robolectric's {@code TelephonyManager} shadow, answering the mobile network's type, data state,
 * service state from {@link NetworkSim}, and configured line number / call state for every instance
 * (Robolectric keeps them per instance). The permission checks stay Robolectric's. Added to the
 * shadow map by {@link SimulatorSandbox}.
 */
@Implements(TelephonyManager.class)
public class SimulatorShadowTelephonyManager extends ShadowTelephonyManager {

  private static volatile String configuredLine1Number;
  private static volatile int configuredCallState = TelephonyManager.CALL_STATE_IDLE;
  private static volatile boolean callStateConfigured;

  public static void setConfiguredLine1Number(Context app, String number) {
    configuredLine1Number = number;
    TelephonyManager tm = app.getSystemService(TelephonyManager.class);
    if (tm != null) {
      ShadowTelephonyManager shadow = Shadow.extract(tm);
      shadow.setLine1Number(number);
    }
  }

  /**
   * The device's line 1 number, as Play services reads it for the phone number hint: not the app's
   * own {@code getLine1Number}, so the privacy audit does not count it as the app's access.
   */
  public static String deviceLine1Number(Context app) {
    String override = configuredLine1Number;
    if (override != null) return override;
    TelephonyManager tm = app.getSystemService(TelephonyManager.class);
    if (tm == null) return null;
    Object shadow = Shadow.extract(tm);
    return shadow instanceof SimulatorShadowTelephonyManager
        ? ((SimulatorShadowTelephonyManager) shadow).superLine1Number()
        : null;
  }

  private String superLine1Number() {
    return super.getLine1Number();
  }

  public static void setConfiguredCallState(Context app, int callState, String incomingNumber) {
    configuredCallState = callState;
    callStateConfigured = true;
    TelephonyManager tm = app.getSystemService(TelephonyManager.class);
    if (tm != null) {
      ShadowTelephonyManager shadow = Shadow.extract(tm);
      shadow.setCallState(callState, incomingNumber);
    }
  }

  public static String configuredLine1Number() {
    return configuredLine1Number;
  }

  public static int configuredCallState() {
    return configuredCallState;
  }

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
    String value = super.getLine1Number();
    String override = configuredLine1Number;
    return override != null ? override : value;
  }

  @Implementation
  @Override
  protected int getCallState() {
    int value = super.getCallState();
    return callStateConfigured ? configuredCallState : value;
  }

  @Implementation(minSdk = Build.VERSION_CODES.S)
  @Override
  protected int getCallStateForSubscription() {
    int value = super.getCallStateForSubscription();
    return callStateConfigured ? configuredCallState : value;
  }
}
