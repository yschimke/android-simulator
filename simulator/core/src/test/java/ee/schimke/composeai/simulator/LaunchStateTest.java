package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class LaunchStateTest {

  @After
  public void tearDown() {
    LaunchState.reset();
    System.clearProperty(LaunchState.PROPERTY);
  }

  @Test
  public void noPropertyMeansNoState() {
    assertFalse(LaunchState.present());
    assertTrue(LaunchState.take("auth").isEmpty());
    assertTrue(LaunchState.remaining().isEmpty());
  }

  @Test
  public void takenSectionsAreNotRemaining() throws Exception {
    System.setProperty(
        LaunchState.PROPERTY,
        "{\"schema\":\"android-simulator-state/v1\",\"name\":\"n\","
            + "\"auth\":{\"email\":\"a@b\"},\"battery\":[{\"level\":5},{\"plugged\":\"none\"}]}");
    assertEquals("n", LaunchState.name());
    assertEquals("a@b", LaunchState.take("auth").get(0).getString("email"));
    assertEquals(2, LaunchState.remaining().get("battery").size());
    assertFalse(LaunchState.remaining().containsKey("auth"));
    assertFalse(LaunchState.remaining().containsKey("name"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsAnUnknownSchema() throws Exception {
    LaunchState.parse(new JSONObject("{\"schema\":\"v2\"}"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsAScalarSection() throws Exception {
    LaunchState.parse(new JSONObject("{\"battery\":12}"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsAnUnresolvedInclude() throws Exception {
    LaunchState.parse(new JSONObject("{\"include\":\"base.yaml\"}"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsUnresolvedDevices() throws Exception {
    LaunchState.parse(new JSONObject("{\"devices\":{\"watch\":{}}}"));
  }
}
