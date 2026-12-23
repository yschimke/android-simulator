package ee.schimke.composeai.simulator.firebase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.firebase.auth.FirebaseAuth;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class FirebaseServicesTest {

  @Before
  public void reset() {
    FirebaseRemoteConfigHost.reset();
    FirebaseAnalyticsHost.clear();
    FirebaseCrashlyticsHost.clear();
    FirebaseAuth.wiredTo = null;
  }

  @After
  public void clearProperties() {
    System.clearProperty(FirebaseEmulatorConfig.PROPERTY);
    System.clearProperty(FirebaseBackend.PROPERTY_LIVE);
  }

  private static FirebaseServices launched(String emulators) {
    if (emulators != null) System.setProperty(FirebaseEmulatorConfig.PROPERTY, emulators);
    FirebaseServices services = new FirebaseServices(null);
    services.install();
    return services;
  }

  private static JSONObject authEmulator(boolean on) throws Exception {
    return new JSONObject().put("authEmulator", on);
  }

  @Test
  public void theAuthEmulatorTurnsOnAndOffInARunningApp() throws Exception {
    System.setProperty(FirebaseEmulatorConfig.PROPERTY, "auth=none");
    List<String> permitted = new ArrayList<>();
    FirebaseServices services =
        new FirebaseServices(null, (host, port) -> permitted.add(host + ":" + port), () -> 0L);
    services.install();
    assertFalse(services.handleCommand(authEmulator(false)).getBoolean("authEmulator"));
    assertEquals("off from the start leaves the app alone", null, FirebaseAuth.wiredTo);

    assertTrue(services.handleCommand(authEmulator(true)).getBoolean("authEmulator"));
    String at = FirebaseAuth.wiredTo;
    assertTrue(at, at.startsWith("127.0.0.1:"));
    assertEquals(List.of(at), permitted);
    assertEquals(
        0,
        services
            .handleCommand(new JSONObject().put("action", "authListUsers"))
            .getJSONArray("userInfo")
            .length());

    JSONObject off = services.handleCommand(authEmulator(false));
    assertFalse(off.getBoolean("authEmulator"));
    assertEquals(
        "still where the app's SDK is",
        "wired",
        off.getJSONObject("wiring").getJSONObject("auth").getString("status"));
    assertTrue(services.handleCommand(authEmulator(true)).getBoolean("authEmulator"));
    assertEquals(at, FirebaseAuth.wiredTo);
  }

  @Test
  public void theAuthEmulatorDoesNotReplaceOneGivenByAddress() throws Exception {
    FirebaseServices services = new FirebaseServices(null);
    services.handleCommand(
        new JSONObject().put("action", "connect").put("spec", "auth=localhost:9099"));
    assertEquals("localhost:9099", FirebaseAuth.wiredTo);
    assertThrows(
        IllegalStateException.class, () -> services.handleCommand(authEmulator(true)));
    assertEquals("localhost:9099", FirebaseAuth.wiredTo);
  }

  @Test
  public void anAppWithFirebaseAuthStartsOnTheAuthEmulator() throws Exception {
    assertTrue(launched(null).statusJson().getBoolean("authEmulator"));
    assertTrue(FirebaseAuth.wiredTo, FirebaseAuth.wiredTo.startsWith("127.0.0.1:"));
  }

  @Test
  public void onlyAnAppWithTheSdkHasFirebaseAuth() {
    ClassLoader without = ClassLoader.getPlatformClassLoader();
    assertFalse(FirebaseEmulatorWiring.bundles(without, FirebaseEmulatorConfig.Service.AUTH));
    ClassLoader with = getClass().getClassLoader();
    assertTrue(FirebaseEmulatorWiring.bundles(with, FirebaseEmulatorConfig.Service.AUTH));
  }

  @Test
  public void otherEmulatorsLeaveAuthOnTheBuiltInOne() throws Exception {
    assertTrue(launched("firestore=8080").statusJson().getBoolean("authEmulator"));
    assertTrue(FirebaseAuth.wiredTo, FirebaseAuth.wiredTo.startsWith("127.0.0.1:"));
  }

  @Test
  public void anAddressForAuthWinsOverTheBuiltInOne() throws Exception {
    assertFalse(launched("auth=localhost:9099").statusJson().getBoolean("authEmulator"));
    assertEquals("localhost:9099", FirebaseAuth.wiredTo);
  }

  @Test
  public void aLaunchCanTurnTheAuthEmulatorOff() throws Exception {
    assertFalse(launched("auth=none").statusJson().getBoolean("authEmulator"));
    assertEquals(null, FirebaseAuth.wiredTo);
  }

  @Test
  public void anAppOnTheRealFirebaseHasNoAuthEmulatorUnlessAsked() throws Exception {
    System.setProperty(FirebaseBackend.PROPERTY_LIVE, "true");
    assertFalse(launched(null).statusJson().getBoolean("authEmulator"));
    assertEquals(null, FirebaseAuth.wiredTo);
    assertTrue(launched("auth=builtin").statusJson().getBoolean("authEmulator"));
  }

  @Test
  public void onlyAChoiceAboutTheAuthEmulatorOutlivesTheLaunch() throws Exception {
    JSONObject byDefault = launched(null).authEmulatorStore().save(null);
    FirebaseServices chosen = launched(null);
    chosen.handleCommand(authEmulator(true));
    JSONObject asked = chosen.authEmulatorStore().save(null);

    System.setProperty(FirebaseBackend.PROPERTY_LIVE, "true");
    FirebaseServices live = new FirebaseServices(null);
    live.authEmulatorStore().load(byDefault);
    live.install();
    assertFalse(live.statusJson().getBoolean("authEmulator"));
    FirebaseServices kept = new FirebaseServices(null);
    kept.authEmulatorStore().load(asked);
    kept.install();
    assertTrue(kept.statusJson().getBoolean("authEmulator"));
  }

  @Test
  public void turnedOffStaysOffThroughARestart() throws Exception {
    FirebaseServices services = launched(null);
    services.handleCommand(authEmulator(false));
    FirebaseServices next = new FirebaseServices(null);
    next.authEmulatorStore().load(services.authEmulatorStore().save(null));
    next.install();
    assertFalse(next.statusJson().getBoolean("authEmulator"));
  }

  @Test
  public void handlesControlChannelCommandsAcrossAllSubsystems() throws Exception {
    FirebaseServices services = new FirebaseServices(null);

    JSONObject status = services.handleCommand(new JSONObject().put("action", "status"));
    assertEquals("demo-simulator", status.getString("projectId"));
    assertTrue(status.getJSONObject("fcm").getString("token").startsWith("sim-fcm-token:"));

    JSONObject rotated =
        services.handleCommand(
            new JSONObject().put("action", "fcmRotateToken").put("token", "tok-99"));
    assertEquals("tok-99", rotated.getString("token"));

    JSONObject rc =
        services.handleCommand(
            new JSONObject()
                .put("action", "remoteConfigSet")
                .put("values", new JSONObject().put("promo_enabled", true)));
    assertEquals(1, rc.getInt("count"));

    FirebaseAnalyticsHost.recordEvent("app_open", java.util.Map.of("source", "push"));
    JSONObject analytics =
        services.handleCommand(new JSONObject().put("action", "analyticsEvents"));
    assertEquals(1, analytics.getInt("count"));

    FirebaseCrashlyticsHost.log("step 1");
    JSONObject crash = services.handleCommand(new JSONObject().put("action", "crashlytics"));
    assertEquals(1, crash.getJSONArray("logs").length());
  }

  @Test
  public void derivesNamespaceFromDatabaseUrl() {
    assertEquals(
        "my-project",
        FirebaseServices.namespaceFromDatabaseUrl("https://my-project.firebaseio.com"));
    assertEquals(
        "my-project-default-rtdb",
        FirebaseServices.namespaceFromDatabaseUrl(
            "https://my-project-default-rtdb.europe-west1.firebasedatabase.app"));
    assertEquals(
        "custom-ns",
        FirebaseServices.namespaceFromDatabaseUrl("http://127.0.0.1:9000/?ns=custom-ns"));
    assertEquals(null, FirebaseServices.namespaceFromDatabaseUrl("http://127.0.0.1:9000"));
  }
}
