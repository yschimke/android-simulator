package ee.schimke.composeai.simulator.shadows;

import android.Manifest;
import android.app.Application;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import ee.schimke.composeai.simulator.Permissions;
import ee.schimke.composeai.simulator.privacy.PrivacyAudit;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSensorManager;

/**
 * Robolectric's {@code SensorManager} shadow, reporting sensor registrations to {@link
 * PrivacyAudit} when privacy auditing is active and enforcing Android 16 (API 36) granular health
 * sensor permissions ({@code android.permission.health.READ_HEART_RATE} replacing {@code
 * BODY_SENSORS} for {@link Sensor#TYPE_HEART_RATE} on targetSdk 36+). Added to the shadow map by
 * {@code SimulatorSandbox}.
 */
@Implements(SensorManager.class)
public class SimulatorShadowSensorManager extends ShadowSensorManager {

  static final String READ_HEART_RATE = "android.permission.health.READ_HEART_RATE";

  @Implementation
  @Override
  protected boolean registerListener(
      SensorEventListener listener, Sensor sensor, int samplingPeriodUs) {
    PrivacyAudit.recordAccess(
        "SensorManager.registerListener",
        "sensors",
        "Device or other IDs",
        sensor != null ? sensor.getStringType() : "sensor");
    if (!hasSensorPermission(sensor)) return false;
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
    if (!hasSensorPermission(sensor)) return false;
    return super.registerListener(listener, sensor, samplingPeriodUs, handler);
  }

  private static boolean hasSensorPermission(Sensor sensor) {
    if (sensor == null || sensor.getType() != Sensor.TYPE_HEART_RATE) return true;
    Application app = RuntimeEnvironment.getApplication();
    if (app == null) return true;
    String needed =
        Build.VERSION.SDK_INT >= 36 && Permissions.targetSdk(app) >= 36
            ? READ_HEART_RATE
            : Manifest.permission.BODY_SENSORS;
    return app.checkSelfPermission(needed) == PackageManager.PERMISSION_GRANTED;
  }
}
