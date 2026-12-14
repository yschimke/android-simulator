package ee.schimke.composeai.simulator.firebase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

public class FirebasePluginTest {

  @Before
  public void reset() {
    FirebaseRemoteConfigHost.reset();
  }

  private static JSONObject set(String key, String value) throws Exception {
    return new JSONObject()
        .put("action", "remoteConfigSet")
        .put("values", new JSONObject().put(key, value));
  }

  @Test
  public void appliesRemoteConfigEarlyAndReturnsTheRestInOrder() throws Exception {
    JSONObject token = new JSONObject().put("action", "fcmRotateToken").put("token", "tok-1");
    JSONObject send = new JSONObject().put("action", "fcmSend").put("data", new JSONObject());

    List<JSONObject> rest =
        FirebasePlugin.applyLaunchState(
            new FirebaseServices(null), List.of(token, set("livery_enabled", "true"), send));

    assertTrue(FirebaseRemoteConfigHost.hasOverride("livery_enabled"));
    assertEquals("true", FirebaseRemoteConfigHost.getStringOverride("livery_enabled"));
    assertEquals(List.of(token, send), rest);
  }

  @Test
  public void laterEntriesWin() throws Exception {
    FirebasePlugin.applyLaunchState(
        new FirebaseServices(null), List.of(set("flag", "a"), set("flag", "b")));

    assertEquals("b", FirebaseRemoteConfigHost.getStringOverride("flag"));
  }

  @Test
  public void clearAppliesEarlyToo() throws Exception {
    List<JSONObject> rest =
        FirebasePlugin.applyLaunchState(
            new FirebaseServices(null),
            List.of(set("flag", "a"), new JSONObject().put("action", " remoteConfigClear ")));

    assertFalse(FirebaseRemoteConfigHost.hasOverride("flag"));
    assertTrue(rest.isEmpty());
  }

  @Test
  public void onlyRemoteConfigActionsApplyEarly() throws Exception {
    JSONObject get = new JSONObject().put("action", "firestoreGet").put("path", "a/b");
    JSONObject status = new JSONObject();

    List<JSONObject> rest =
        FirebasePlugin.applyLaunchState(new FirebaseServices(null), List.of(get, status));

    assertEquals(List.of(get, status), rest);
  }

  @Test
  public void aBadActionNamesTheSection() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                FirebasePlugin.applyLaunchState(
                    new FirebaseServices(null),
                    List.of(new JSONObject().put("action", "remoteConfigNope"))));

    assertTrue(e.getMessage(), e.getMessage().startsWith("state section 'firebase': "));
    assertTrue(e.getMessage(), e.getMessage().contains("remoteConfigNope"));
  }
}
