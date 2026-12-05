package ee.schimke.composeai.simulator;

import android.app.Application;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorManager;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.SensorEventBuilder;
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;

/**
 * Virtual hardware sensors, as Android Studio's Extended Controls (Virtual Sensors), the emulator's
 * gRPC {@code setSensor} / {@code getSensor} / {@code setPhysicalModel}, and {@code adb emu sensor}
 * drive them. Each sensor is registered lazily with Robolectric's {@code SensorManager} and reports
 * updates to every registered {@code SensorEventListener}.
 */
final class DeviceSensors {

  /** {@code Sensor.TYPE_HINGE_ANGLE}, added in API 30. */
  static final int TYPE_HINGE_ANGLE = 36;

  private static final class Spec {
    final String name;
    final int type;
    final float[] defaults;

    Spec(String name, int type, float... defaults) {
      this.name = name;
      this.type = type;
      this.defaults = defaults;
    }
  }

  private static final Map<String, Spec> SPECS = new LinkedHashMap<>();

  static {
    registerSpec("acceleration", Sensor.TYPE_ACCELEROMETER, 0f, 9.81f, 0f);
    registerSpec("gyroscope", Sensor.TYPE_GYROSCOPE, 0f, 0f, 0f);
    registerSpec("magnetic-field", Sensor.TYPE_MAGNETIC_FIELD, 0f, 5.9f, -48.4f);
    registerSpec("orientation", Sensor.TYPE_ORIENTATION, 0f, 0f, 0f);
    registerSpec("temperature", Sensor.TYPE_AMBIENT_TEMPERATURE, 20f);
    registerSpec("proximity", Sensor.TYPE_PROXIMITY, 5f);
    registerSpec("light", Sensor.TYPE_LIGHT, 1000f);
    registerSpec("pressure", Sensor.TYPE_PRESSURE, 1013.25f);
    registerSpec("humidity", Sensor.TYPE_RELATIVE_HUMIDITY, 50f);
    registerSpec("heart-rate", Sensor.TYPE_HEART_RATE, 72f);
    registerSpec("hinge-angle", TYPE_HINGE_ANGLE, 180f);
  }

  private static void registerSpec(String name, int type, float... defaults) {
    SPECS.put(name, new Spec(name, type, defaults));
  }

  private static final Map<String, float[]> currentValues = new LinkedHashMap<>();

  private DeviceSensors() {}

  /** Normalises aliases such as {@code magnetic_field}, {@code hinge-angle0}, {@code accel}. */
  static String canonicalName(String raw) {
    if (raw == null) return null;
    String key = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
    switch (key) {
      case "accel":
      case "accelerometer":
      case "acceleration":
        return "acceleration";
      case "gyro":
      case "gyroscope":
        return "gyroscope";
      case "magnetic":
      case "magnetic-field":
      case "magnetometer":
        return "magnetic-field";
      case "orientation":
        return "orientation";
      case "temp":
      case "temperature":
      case "ambient-temperature":
        return "temperature";
      case "proximity":
        return "proximity";
      case "light":
        return "light";
      case "pressure":
        return "pressure";
      case "humidity":
      case "relative-humidity":
        return "humidity";
      case "heart-rate":
      case "heartrate":
        return "heart-rate";
      case "hinge-angle":
      case "hinge-angle0":
      case "hinge":
        return "hinge-angle";
      default:
        return SPECS.containsKey(key) ? key : null;
    }
  }

  /**
   * The {@code sensor} command: with {@code name} and {@code values}, updates and dispatches that
   * sensor; with {@code name} alone, returns its current values; with neither, lists all sensors.
   */
  static JSONObject command(Application app, JSONObject c) throws JSONException {
    if (!c.has("name") || c.isNull("name")) {
      JSONObject sensors = new JSONObject();
      StringBuilder status = new StringBuilder();
      for (Spec spec : SPECS.values()) {
        float[] vals = valuesOf(spec);
        sensors.put(spec.name, toArray(vals));
        status.append(spec.name).append(": enabled.\n");
      }
      return new Protocol.Json()
          .put("sensors", sensors)
          .put("output", status.toString().trim())
          .object();
    }
    String raw = c.getString("name");
    String name = canonicalName(raw);
    if (name == null) {
      throw new IllegalArgumentException(
          "unknown sensor " + raw + " (" + String.join(", ", SPECS.keySet()) + ")");
    }
    Spec spec = SPECS.get(name);
    if (c.has("values") && !c.isNull("values")) {
      JSONArray arr = c.getJSONArray("values");
      float[] vals = new float[Math.max(spec.defaults.length, arr.length())];
      Arrays.fill(vals, 0f);
      for (int i = 0; i < arr.length(); i++) {
        vals[i] = (float) arr.getDouble(i);
      }
      set(app, name, vals);
    }
    float[] vals = valuesOf(spec);
    return new Protocol.Json()
        .put("name", name)
        .put("type", spec.type)
        .put("values", toArray(vals))
        .put("output", name + " = " + formatColon(vals))
        .object();
  }

  /** Updates [name] to [values] and delivers a {@code SensorEvent} to registered listeners. */
  static void set(Application app, String name, float... values) {
    String canonical = canonicalName(name);
    if (canonical == null) return;
    Spec spec = SPECS.get(canonical);
    float[] copy = Arrays.copyOf(values, Math.max(1, values.length));
    currentValues.put(canonical, copy);
    if (app == null) return;
    try {
      SensorManager manager = app.getSystemService(SensorManager.class);
      if (manager == null) return;
      ShadowSensorManager shadow = Shadow.extract(manager);
      Sensor sensor = manager.getDefaultSensor(spec.type);
      if (sensor == null) {
        sensor = ShadowSensor.newInstance(spec.type);
        ShadowSensor sensorShadow = Shadow.extract(sensor);
        sensorShadow.setName(canonical + " (simulator)");
        shadow.addSensor(sensor);
      }
      SensorEvent event =
          SensorEventBuilder.newBuilder()
              .setSensor(sensor)
              .setTimestamp(SystemClock.elapsedRealtimeNanos())
              .setValues(copy)
              .build();
      shadow.sendSensorEventToListeners(event, sensor);
    } catch (RuntimeException | LinkageError ignored) {
      // Plain JVM tests or stripped sandboxes have no SensorManager.
    }
  }

  /** Updates the hinge angle sensor when running inside an Android sandbox. */
  static void setHingeAngle(float degrees) {
    Application app;
    try {
      app = RuntimeEnvironment.getApplication();
    } catch (RuntimeException | LinkageError e) {
      app = null;
    }
    set(app, "hinge-angle", degrees);
  }

  static float[] valuesOf(String name) {
    String canonical = canonicalName(name);
    if (canonical == null) return null;
    return valuesOf(SPECS.get(canonical));
  }

  private static float[] valuesOf(Spec spec) {
    float[] stored = currentValues.get(spec.name);
    return stored != null ? stored : spec.defaults;
  }

  private static JSONArray toArray(float[] vals) throws JSONException {
    JSONArray arr = new JSONArray();
    for (float v : vals) arr.put((double) v);
    return arr;
  }

  private static String formatColon(float[] vals) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < vals.length; i++) {
      if (i > 0) sb.append(':');
      sb.append(vals[i]);
    }
    return sb.toString();
  }
}
