package ee.schimke.composeai.simulator.shadows;

import android.hardware.Sensor;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import ee.schimke.composeai.simulator.privacy.PrivacyAudit;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSensorManager;

/**
 * Robolectric's {@code SensorManager} shadow, reporting sensor registrations to {@link
 * PrivacyAudit} when privacy auditing is active. Added to the shadow map by {@code
 * SimulatorSandbox}.
 */
@Implements(SensorManager.class)
public class SimulatorShadowSensorManager extends ShadowSensorManager {

  @Implementation
  @Override
  protected boolean registerListener(
      SensorEventListener listener, Sensor sensor, int samplingPeriodUs) {
    PrivacyAudit.recordAccess(
        "SensorManager.registerListener",
        "sensors",
        "Device or other IDs",
        sensor != null ? sensor.getStringType() : "sensor");
    return super.registerListener(listener, sensor, samplingPeriodUs);
  }

  @Implementation
  @Override
  protected boolean registerListener(
      SensorEventListener listener, Sensor sensor, int samplingPeriodUs, Handler handler) {
    PrivacyAudit.recordAccess(
        "SensorManager.registerListener",
        "sensors",
        "Device or other IDs",
        sensor != null ? sensor.getStringType() : "sensor");
    return super.registerListener(listener, sensor, samplingPeriodUs, handler);
  }
}
