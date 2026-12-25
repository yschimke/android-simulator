package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** End-to-end sandbox tests for foldable folding, virtual sensors, battery/location, and rotation. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class EmulatorControlsRobolectricTest {

  private Application app;
  private Navigator navigator;
  private DeviceDisplay display;
  private DeviceState state;
  private Device device;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    navigator = new Navigator(app, Protocol.create());
    display = new DeviceDisplay(app, navigator);
    state = new DeviceState(app, navigator);
    device = new Device(app, navigator, display);
  }

  @Test
  public void foldablePostureAndDeviceStateSwitchCoverAndInnerDisplays() throws Exception {
    JSONObject unfolded = display.command("device", new JSONObject().put("value", "foldable"));
    assertEquals("foldable", unfolded.getString("preset"));
    assertEquals(673, unfolded.getInt("widthDp"));
    assertEquals(841, unfolded.getInt("heightDp"));
    assertEquals("flat", unfolded.getJSONObject("fold").getString("posture"));

    // Folding closed via `fold` switches to the outer cover screen (foldable-folded).
    JSONObject folded =
        display.command(
            "fold", new JSONObject().put("value", "close").put("durationMs", 0));
    assertEquals("foldable-folded", folded.getString("preset"));
    assertEquals(411, folded.getInt("widthDp"));
    assertEquals(891, folded.getInt("heightDp"));
    assertEquals(0.0, folded.getJSONObject("hinge").getDouble("angle"), 0.01);

    // cmd device_state print-state reports CLOSED (0), and setting 1 unfolds to HALF_OPENED.
    JSONObject current =
        display.command("deviceState", new JSONObject().put("op", "get"));
    assertEquals(0, current.getInt("identifier"));
    assertEquals("CLOSED", current.getString("name"));
    assertEquals("DeviceState{identifier=0, name='CLOSED'}", current.getString("output"));

    JSONObject half =
        display.command(
            "deviceState", new JSONObject().put("op", "set").put("state", "1"));
    assertEquals(1, half.getInt("identifier"));
    assertEquals("HALF_OPENED", half.getString("name"));
    JSONObject afterHalf = display.describe();
    assertEquals("foldable", afterHalf.getString("preset"));
    assertEquals(673, afterHalf.getInt("widthDp"));

    // Hinge angle < 30 folds closed again; >= 150 unfolds flat and updates hinge-angle sensor.
    JSONObject closedByAngle =
        display.command("fold", new JSONObject().put("angle", 15.0).put("durationMs", 0));
    assertEquals("foldable-folded", closedByAngle.getString("preset"));
    assertEquals(15f, DeviceSensors.valuesOf("hinge-angle")[0], 0.01f);

    JSONObject openByAngle =
        display.command("fold", new JSONObject().put("angle", 175.0).put("durationMs", 0));
    assertEquals("foldable", openByAngle.getString("preset"));
    assertEquals("flat", openByAngle.getJSONObject("fold").getString("posture"));
    assertEquals(175f, DeviceSensors.valuesOf("hinge-angle")[0], 0.01f);
  }

  @Test
  public void virtualSensorsDeliverEventsToSensorManagerListeners() throws Exception {
    // Prime sensor registration so getDefaultSensor finds both sensors, then attach listeners.
    state.command(
        "sensor",
        new JSONObject()
            .put("name", "light")
            .put("values", new JSONArray().put(100.0)));
    state.command(
        "sensor",
        new JSONObject()
            .put("name", "acceleration")
            .put("values", new JSONArray().put(0.0).put(9.8).put(0.0)));
    SensorManager manager = app.getSystemService(SensorManager.class);
    Sensor light = manager.getDefaultSensor(Sensor.TYPE_LIGHT);
    Sensor accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
    assertNotNull(light);
    assertNotNull(accel);
    List<Float> heardLight = new ArrayList<>();
    List<Float> heardAccel = new ArrayList<>();
    SensorEventListener lightListener =
        new SensorEventListener() {
          @Override
          public void onSensorChanged(SensorEvent event) {
            heardLight.add(event.values[0]);
          }

          @Override
          public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };
    SensorEventListener accelListener =
        new SensorEventListener() {
          @Override
          public void onSensorChanged(SensorEvent event) {
            // Accelerometer listeners expect 3 values; receiving a 1-value light event would fail.
            heardAccel.add(event.values[2]);
          }

          @Override
          public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };
    manager.registerListener(lightListener, light, SensorManager.SENSOR_DELAY_NORMAL);
    manager.registerListener(accelListener, accel, SensorManager.SENSOR_DELAY_NORMAL);
    try {
      state.command(
          "sensor",
          new JSONObject()
              .put("name", "light")
              .put("values", new JSONArray().put(850.5)));
      assertEquals(1, heardLight.size());
      assertEquals(850.5f, heardLight.get(0), 0.01f);
      assertTrue(heardAccel.isEmpty());
    } finally {
      manager.unregisterListener(lightListener);
      manager.unregisterListener(accelListener);
    }
  }

  @Test
  public void batteryAndLocationSupportReadOnlyQueriesAndDumpsysOutput() throws Exception {
    JSONObject updated =
        state.command(
            "battery",
            new JSONObject()
                .put("level", 33)
                .put("plugged", "usb")
                .put("health", "overheat")
                .put("status", "charging")
                .put("present", true));
    assertEquals(33, updated.getInt("level"));
    assertEquals("usb", updated.getString("plugged"));
    assertEquals("overheat", updated.getString("health"));
    assertTrue(updated.getString("output").contains("USB powered: true"));
    assertTrue(updated.getString("output").contains("level: 33"));

    JSONObject readOnly = state.command("battery", new JSONObject());
    assertEquals(33, readOnly.getInt("level"));

    state.command(
        "location",
        new JSONObject()
            .put("lat", 48.8566)
            .put("lng", 2.3522)
            .put("altitude", 35.0)
            .put("speed", 2.0)
            .put("bearing", 90.0));
    JSONObject loc = state.command("location", new JSONObject().put("op", "get"));
    assertEquals(48.8566, loc.getDouble("lat"), 0.0001);
    assertEquals(2.3522, loc.getDouble("lng"), 0.0001);
    assertEquals(35.0, loc.getDouble("altitude"), 0.01);
    assertTrue(loc.getString("output").contains("48.856600,2.352200"));
  }

  @Test
  public void settingsSupportsUserRotationAndDefaultScreenBrightness() throws Exception {
    JSONObject brightness =
        device.settings(
            new JSONObject()
                .put("op", "get")
                .put("namespace", "system")
                .put("key", "screen_brightness"));
    assertEquals("128", brightness.getString("value"));

    JSONObject putRot =
        device.settings(
            new JSONObject()
                .put("op", "put")
                .put("namespace", "system")
                .put("key", "user_rotation")
                .put("value", "1"));
    assertEquals("rotation 90 degrees", putRot.getString("effect"));
    assertEquals(1, display.rotation());
  }

  @Test
  public void foldablesPostureForAngleMatchesStandardRanges() {
    assertEquals("closed", Foldables.postureForAngle(0f));
    assertEquals("closed", Foldables.postureForAngle(30f));
    assertEquals("half-opened", Foldables.postureForAngle(31f));
    assertEquals("half-opened", Foldables.postureForAngle(90f));
    assertEquals("half-opened", Foldables.postureForAngle(149f));
    assertEquals("flat", Foldables.postureForAngle(150f));
    assertEquals("flat", Foldables.postureForAngle(180f));
  }
}
