package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class FoldablesAndSensorsTest {

  @Test
  public void hingeAnglesMapToStandardFoldablePostures() {
    assertEquals("shut", DisplayGeometry.postureAt(0f));
    assertEquals("shut", DisplayGeometry.postureAt(29f));
    assertEquals("half-opened", DisplayGeometry.postureAt(30f));
    assertEquals("half-opened", DisplayGeometry.postureAt(90f));
    assertEquals("half-opened", DisplayGeometry.postureAt(149f));
    assertEquals("flat", DisplayGeometry.postureAt(150f));
    assertEquals("flat", DisplayGeometry.postureAt(180f));
  }

  @Test
  public void sensorNamesNormalizeAndUpdateState() throws Exception {
    assertEquals("acceleration", DeviceSensors.canonicalName("accel"));
    assertEquals("magnetic-field", DeviceSensors.canonicalName("magnetic_field"));
    assertEquals("temperature", DeviceSensors.canonicalName("ambient_temperature"));
    assertEquals("hinge-angle", DeviceSensors.canonicalName("hinge_angle0"));
    assertEquals("heart-rate", DeviceSensors.canonicalName("heartrate"));
    assertNull(DeviceSensors.canonicalName("not-a-sensor"));

    JSONObject list = DeviceSensors.command(null, new JSONObject());
    assertNotNull(list.getJSONObject("sensors"));
    assertTrue(list.getString("output").contains("acceleration: enabled."));
    assertTrue(list.getString("output").contains("hinge-angle: enabled."));

    JSONObject set =
        DeviceSensors.command(
            null,
            new JSONObject()
                .put("name", "temperature")
                .put("values", new JSONArray().put(27.5)));
    assertEquals("temperature", set.getString("name"));
    assertEquals(27.5, set.getJSONArray("values").getDouble(0), 0.001);
    assertEquals("temperature = 27.5", set.getString("output"));

    JSONObject get = DeviceSensors.command(null, new JSONObject().put("name", "temp"));
    assertEquals(27.5, get.getJSONArray("values").getDouble(0), 0.001);
  }
}
