package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Digital Asset Links on Restore Credentials' create: {@code report}, {@code enforce}, {@code off}. */
public class AssetLinksTest {

  private static final String PKG = "ee.schimke.harc";
  private static final String RP_ID = "yschimke.github.io";
  private static final String ORIGIN = "android:apk-key-hash:abc";

  /** A stand-in for the debug keystore's certificate: any bytes hash the same way. */
  private static final byte[] DEBUG_CERT = "debug certificate".getBytes(StandardCharsets.UTF_8);

  private static final byte[] RELEASE_CERT = "release certificate".getBytes(StandardCharsets.UTF_8);

  private static final String DEBUG = AssetLinks.fingerprint(DEBUG_CERT);
  private static final String RELEASE = AssetLinks.fingerprint(RELEASE_CERT);

  private RestoreCredentialSim sim;
  private final List<String> fetched = new ArrayList<>();
  private final List<JSONObject> events = new ArrayList<>();

  @Before
  public void setUp() {
    sim = RestoreCredentialSim.installForTest(Runnable::run);
    BlockStoreSim.installForTest(Runnable::run);
    sim.events(
        (name, body) -> {
          try {
            events.add(body.put("event", name));
          } catch (org.json.JSONException e) {
            throw new AssertionError(e);
          }
        });
  }

  @After
  public void tearDown() {
    RestoreCredentialSim.resetCurrent();
    BlockStoreSim.resetCurrent();
  }

  private static String createJson() throws Exception {
    String b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
    return new JSONObject()
        .put("challenge", b64)
        .put("rp", new JSONObject().put("id", RP_ID).put("name", "Terrazzo"))
        .put("user", new JSONObject().put("id", b64).put("name", "vault"))
        .toString();
  }

  private static JSONArray statements(String pkg, String fingerprint, String... relations)
      throws Exception {
    JSONArray relation = new JSONArray();
    for (String r : relations) relation.put(r);
    return new JSONArray()
        .put(
            new JSONObject()
                .put("relation", relation)
                .put(
                    "target",
                    new JSONObject()
                        .put("namespace", "android_app")
                        .put("package_name", pkg)
                        .put("sha256_cert_fingerprints", new JSONArray().put(fingerprint))));
  }

  /** Serves [body] as {@code application/json} for every URL, recording each. */
  private void serve(JSONArray body) {
    sim.fetcher(
        url -> {
          fetched.add(url);
          return new AssetLinks.Response(200, "application/json", null, body.toString());
        });
  }

  private void mode(String mode) throws Exception {
    sim.command(new JSONObject().put("assetLinksMode", mode));
  }

  private JSONObject lastCheck() throws Exception {
    return sim.command(new JSONObject()).getJSONObject("assetLinks").getJSONObject("last").getJSONObject(PKG);
  }

  @Test
  public void theFingerprintIsKeytoolsColonSeparatedUppercaseHex() {
    assertTrue(DEBUG, DEBUG.matches("([0-9A-F]{2}:){31}[0-9A-F]{2}"));
  }

  @Test
  public void aListedDebugFingerprintPasses() throws Exception {
    serve(statements(PKG, DEBUG, AssetLinks.GET_LOGIN_CREDS));
    mode("enforce");
    RestoreCredentialSim.Outcome created = sim.create(PKG, createJson(), false, ORIGIN, DEBUG);
    assertEquals(0, created.status);
    assertEquals(List.of("https://yschimke.github.io/.well-known/assetlinks.json"), fetched);
    JSONObject check = lastCheck();
    assertTrue(check.getBoolean("checked"));
    assertTrue(check.getBoolean("ok"));
    assertEquals(AssetLinks.OK, check.getString("reason"));
    assertEquals(AssetLinks.SOURCE_NETWORK, check.getString("source"));
    assertEquals(AssetLinks.GET_LOGIN_CREDS, check.getString("relation"));
    assertEquals(DEBUG, check.getString("fingerprint"));
    assertEquals(RP_ID, check.getString("rpId"));
    assertEquals(PKG, check.getString("package"));
    JSONObject key = sim.command(new JSONObject()).getJSONObject("packages").getJSONObject(PKG);
    assertTrue(key.getJSONObject("assetLinks").getBoolean("ok"));
  }

  @Test
  public void handleAllUrlsAloneIsAccepted() throws Exception {
    serve(statements(PKG, DEBUG, AssetLinks.HANDLE_ALL_URLS));
    mode("enforce");
    assertEquals(0, sim.create(PKG, createJson(), false, ORIGIN, DEBUG).status);
    assertEquals(AssetLinks.HANDLE_ALL_URLS, lastCheck().getString("relation"));
  }

  @Test
  public void anUnlistedFingerprintIsReportedButCreatesInReportMode() throws Exception {
    serve(statements(PKG, RELEASE, AssetLinks.GET_LOGIN_CREDS));
    RestoreCredentialSim.Outcome created = sim.create(PKG, createJson(), true, ORIGIN, DEBUG);
    assertEquals(0, created.status);
    JSONObject check = lastCheck();
    assertEquals("report", check.getString("mode"));
    assertTrue(check.getBoolean("checked"));
    assertFalse(check.getBoolean("ok"));
    assertEquals(AssetLinks.FINGERPRINT_NOT_LISTED, check.getString("reason"));
    assertEquals("What the app would have to publish", DEBUG, check.getString("fingerprint"));
    assertEquals(RELEASE, check.getJSONArray("listedFingerprints").getString(0));

    JSONArray history = sim.command(new JSONObject()).getJSONArray("history");
    JSONObject entry = history.getJSONObject(0);
    assertEquals("assetLinks", entry.getString("op"));
    assertFalse(entry.getBoolean("ok"));
    // The create's own entry keeps its shape, so a test comparing it whole still matches.
    JSONObject create = history.getJSONObject(1);
    assertEquals(create.toString(), 3, create.length());
    assertEquals("create", create.getString("op"));
    assertEquals(PKG, create.getString("package"));
    assertEquals("created (cloud)", create.getString("outcome"));

    assertEquals(1, events.size());
    assertEquals("restoreCredential", events.get(0).getString("event"));
    assertEquals("assetLinks", events.get(0).getString("op"));
    assertEquals(AssetLinks.FINGERPRINT_NOT_LISTED, events.get(0).getString("reason"));
  }

  @Test
  public void anUnlistedFingerprintFailsCreateInEnforceMode() throws Exception {
    serve(statements(PKG, RELEASE, AssetLinks.GET_LOGIN_CREDS));
    mode("enforce");
    RestoreCredentialSim.Outcome created = sim.create(PKG, createJson(), true, ORIGIN, DEBUG);
    assertEquals(RestoreCredentialSim.STATUS_FIDO_FAILURE, created.status);
    assertEquals(RestoreCredentialSim.NOT_VALIDATED, created.message);
    assertFalse("No key", sim.command(new JSONObject()).getJSONObject("packages").has(PKG));
    assertEquals(AssetLinks.FINGERPRINT_NOT_LISTED, lastCheck().getString("reason"));
    JSONArray history = sim.command(new JSONObject()).getJSONArray("history");
    assertEquals(
        "FIDO_FAILURE: asset links fingerprint-not-listed",
        history.getJSONObject(1).getString("outcome"));
  }

  @Test
  public void anotherPackagesStatementDoesNotCount() throws Exception {
    serve(statements("ee.schimke.other", DEBUG, AssetLinks.GET_LOGIN_CREDS));
    mode("enforce");
    assertEquals(
        RestoreCredentialSim.STATUS_FIDO_FAILURE,
        sim.create(PKG, createJson(), false, ORIGIN, DEBUG).status);
    assertEquals(AssetLinks.PACKAGE_NOT_LISTED, lastCheck().getString("reason"));
  }

  @Test
  public void aStatementWithoutACredentialsRelationFails() throws Exception {
    serve(statements(PKG, DEBUG, "delegate_permission/common.use_as_origin"));
    RestoreCredentialSim.Outcome created = sim.create(PKG, createJson(), false, ORIGIN, DEBUG);
    assertEquals(0, created.status);
    assertEquals(AssetLinks.RELATION_MISSING, lastCheck().getString("reason"));
  }

  @Test
  public void aFixtureCopyIsReadInsteadOfTheNetwork() throws Exception {
    serve(new JSONArray());
    sim.command(
        new JSONObject()
            .put(
                "assetLinks",
                new JSONObject().put(RP_ID, statements(PKG, DEBUG, AssetLinks.GET_LOGIN_CREDS))));
    assertFalse(sim.fetchesAssetLinks(createJson()));
    mode("enforce");
    assertEquals(0, sim.create(PKG, createJson(), false, ORIGIN, DEBUG).status);
    assertTrue("No fetch", fetched.isEmpty());
    JSONObject check = lastCheck();
    assertTrue(check.getBoolean("ok"));
    assertEquals(AssetLinks.SOURCE_FIXTURE, check.getString("source"));
    assertEquals(
        RP_ID, sim.command(new JSONObject()).getJSONObject("assetLinks").getJSONArray("fixtures").getString(0));

    // null removes the copy: the network again.
    sim.command(new JSONObject().put("assetLinks", new JSONObject().put(RP_ID, JSONObject.NULL)));
    assertTrue(sim.fetchesAssetLinks(createJson()));
  }

  @Test
  public void fetchErrorsAreRecordedByKind() throws Exception {
    sim.fetcher(
        url -> {
          throw new UnknownHostException(RP_ID);
        });
    assertEquals(0, sim.create(PKG, createJson(), false, ORIGIN, DEBUG).status);
    JSONObject check = lastCheck();
    assertFalse(check.getBoolean("checked"));
    assertFalse(check.getBoolean("ok"));
    assertEquals(AssetLinks.DNS, check.getString("reason"));
    assertEquals(AssetLinks.SOURCE_NETWORK, check.getString("source"));
    assertEquals(DEBUG, check.getString("fingerprint"));

    sim.fetcher(
        url -> {
          throw new SocketTimeoutException("read timed out");
        });
    sim.create(PKG, createJson(), false, ORIGIN, DEBUG);
    assertEquals(AssetLinks.TIMEOUT, lastCheck().getString("reason"));

    sim.fetcher(url -> new AssetLinks.Response(404, "text/html", null, null));
    sim.create(PKG, createJson(), false, ORIGIN, DEBUG);
    assertEquals("http-404", lastCheck().getString("reason"));
    assertEquals(404, lastCheck().getInt("httpStatus"));

    sim.fetcher(url -> new AssetLinks.Response(301, null, "https://elsewhere/", null));
    sim.create(PKG, createJson(), false, ORIGIN, DEBUG);
    assertEquals(AssetLinks.REDIRECT, lastCheck().getString("reason"));

    sim.fetcher(url -> new AssetLinks.Response(200, "text/html", null, "[]"));
    sim.create(PKG, createJson(), false, ORIGIN, DEBUG);
    assertEquals(AssetLinks.CONTENT_TYPE, lastCheck().getString("reason"));

    sim.fetcher(url -> new AssetLinks.Response(200, "application/json", null, "{\"not\":1}"));
    sim.create(PKG, createJson(), false, ORIGIN, DEBUG);
    assertEquals(AssetLinks.BAD_JSON, lastCheck().getString("reason"));

    mode("enforce");
    assertEquals(
        "Enforced, an unreachable file fails too",
        RestoreCredentialSim.STATUS_FIDO_FAILURE,
        sim.create(PKG, createJson(), false, ORIGIN, DEBUG).status);
  }

  @Test
  public void offDoesNoFetchAndNoCheck() throws Exception {
    serve(statements(PKG, RELEASE, AssetLinks.GET_LOGIN_CREDS));
    mode("off");
    assertFalse(sim.fetchesAssetLinks(createJson()));
    assertEquals(0, sim.create(PKG, createJson(), false, ORIGIN, DEBUG).status);
    assertTrue(fetched.isEmpty());
    assertTrue(events.isEmpty());
    JSONObject check = lastCheck();
    assertFalse(check.getBoolean("checked"));
    assertFalse(check.has("ok"));
    assertEquals(AssetLinks.OFF, check.getString("reason"));
    assertEquals(DEBUG, check.getString("fingerprint"));
    JSONArray history = sim.command(new JSONObject()).getJSONArray("history");
    assertEquals(1, history.length());
    assertEquals("create", history.getJSONObject(0).getString("op"));
  }

  @Test
  public void aBadModeOrDocumentIsRefused() throws Exception {
    try {
      mode("strict");
      throw new AssertionError("strict is no mode");
    } catch (IllegalArgumentException expected) {
      assertNotNull(expected.getMessage());
    }
    try {
      sim.command(new JSONObject().put("assetLinks", new JSONObject().put(RP_ID, "nope")));
      throw new AssertionError("a string is no statement list");
    } catch (IllegalArgumentException expected) {
      assertNotNull(expected.getMessage());
    }
    assertNull(AssetLinks.mode("strict"));
    assertEquals("enforce", AssetLinks.mode(" Enforce "));
  }

  @Test
  public void clearingTheAppsDataDuringTheCheckLeavesNoKey() throws Exception {
    java.util.concurrent.CountDownLatch fetching = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    String body = statements(PKG, DEBUG, AssetLinks.GET_LOGIN_CREDS).toString();
    sim.fetcher(
        url -> {
          fetching.countDown();
          try {
            release.await();
          } catch (InterruptedException e) {
            throw new java.io.IOException(e);
          }
          return new AssetLinks.Response(200, "application/json", null, body);
        });
    // As onCreate does: the generation is the call's, taken before the check starts.
    int generation = sim.generation(PKG);
    RestoreCredentialSim.Outcome[] outcome = new RestoreCredentialSim.Outcome[1];
    Thread worker =
        new Thread(
            () -> {
              try {
                outcome[0] = sim.create(PKG, createJson(), true, ORIGIN, DEBUG, generation);
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            });
    worker.start();
    assertTrue(fetching.await(10, java.util.concurrent.TimeUnit.SECONDS));
    sim.appDataCleared(PKG); // pm clear, while the fetch is still running
    release.countDown();
    worker.join(10_000);

    assertEquals(RestoreCredentialSim.STATUS_INTERNAL_FAILURE, outcome[0].status);
    JSONObject state = sim.command(new JSONObject());
    assertFalse("The cleared key does not come back", state.getJSONObject("packages").has(PKG));
    JSONArray history = state.getJSONArray("history");
    assertEquals(
        RestoreCredentialSim.CLEARED_DURING_CREATE,
        history.getJSONObject(history.length() - 1).getString("outcome"));

    // A create made after the clear is not affected.
    assertEquals(0, sim.create(PKG, createJson(), true, ORIGIN, DEBUG).status);
    assertTrue(sim.command(new JSONObject()).getJSONObject("packages").has(PKG));
  }

  @Test
  public void aClearCommandCancelsACreateStillCheckingInsteadOfWaitingForIt() throws Exception {
    java.util.concurrent.CountDownLatch fetching = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    String body = statements(PKG, DEBUG, AssetLinks.GET_LOGIN_CREDS).toString();
    sim.fetcher(
        url -> {
          fetching.countDown();
          try {
            release.await();
          } catch (InterruptedException e) {
            throw new java.io.IOException(e);
          }
          return new AssetLinks.Response(200, "application/json", null, body);
        });
    // As onCreate does: the call's generation, and the create counted as in flight.
    int generation = sim.generation(PKG);
    sim.beginAsyncCreate();
    RestoreCredentialSim.Outcome[] outcome = new RestoreCredentialSim.Outcome[1];
    Thread worker =
        new Thread(
            () -> {
              try {
                outcome[0] = sim.create(PKG, createJson(), true, ORIGIN, DEBUG, generation);
              } catch (Exception e) {
                throw new AssertionError(e);
              } finally {
                sim.endAsyncCreate();
              }
            });
    worker.start();
    assertTrue(fetching.await(10, java.util.concurrent.TimeUnit.SECONDS));

    JSONObject[] reply = new JSONObject[1];
    Thread clear =
        new Thread(
            () -> {
              try {
                reply[0] =
                    sim.command(new JSONObject().put("action", "clear").put("package", PKG));
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            });
    clear.start();
    // The clear takes effect while the fetch is still blocked, not after the create finishes.
    long deadline = System.currentTimeMillis() + 10_000;
    while (sim.generation(PKG) == generation && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
    }
    assertTrue("the clear did not wait for the create", sim.generation(PKG) != generation);
    release.countDown();
    worker.join(10_000);
    clear.join(10_000);

    assertEquals(RestoreCredentialSim.STATUS_INTERNAL_FAILURE, outcome[0].status);
    assertNotNull("The reply still comes, once the create settled", reply[0]);
    assertFalse(reply[0].getJSONObject("packages").has(PKG));
    assertFalse(sim.command(new JSONObject()).getJSONObject("packages").has(PKG));
  }

  @Test
  public void anInvalidLaunchConfigurationFailsTheLaunch() throws Exception {
    try {
      ee.schimke.composeai.simulator.LaunchState.load(
          new JSONObject()
              .put("schema", "android-simulator-state/v1")
              .put("restoreCredential", new JSONObject().put("assetLinksMode", "enfore")));
      try {
        sim.configureFromLaunch();
        throw new AssertionError("a bad mode in a fixture must not be ignored");
      } catch (IllegalArgumentException expected) {
        assertTrue(
            expected.getMessage(),
            expected.getMessage().startsWith("state section 'restoreCredential':")
                && expected.getMessage().contains("enfore"));
      }
    } finally {
      ee.schimke.composeai.simulator.LaunchState.reset();
    }
    System.setProperty(AssetLinks.MODE_PROPERTY, "strict");
    try {
      sim.configureFromLaunch();
      throw new AssertionError("a bad mode property must not be ignored");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().contains("strict"));
    } finally {
      System.clearProperty(AssetLinks.MODE_PROPERTY);
    }
    System.setProperty(AssetLinks.DOCUMENTS_PROPERTY, "{\"example.com\":\"nope\"}");
    try {
      sim.configureFromLaunch();
      throw new AssertionError("a bad asset-links document must not be ignored");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().contains("example.com"));
    } finally {
      System.clearProperty(AssetLinks.DOCUMENTS_PROPERTY);
    }
    // A valid one applies.
    System.setProperty(AssetLinks.MODE_PROPERTY, "enforce");
    try {
      sim.configureFromLaunch();
      assertEquals(
          "enforce", sim.command(new JSONObject()).getJSONObject("assetLinks").getString("mode"));
    } finally {
      System.clearProperty(AssetLinks.MODE_PROPERTY);
    }
  }

  @Test
  public void aFixturesClearRunsAfterTheSnapshotsKeysAreRestored() throws Exception {
    // A snapshot holding the app's restore key, as a restart's or a restore's play-services.json.
    serve(statements(PKG, DEBUG, AssetLinks.GET_LOGIN_CREDS));
    assertEquals(0, sim.create(PKG, createJson(), true, ORIGIN, DEBUG).status);
    JSONObject saved =
        new JSONObject()
            .put(
                RestoreCredentialSim.STORE_NAME,
                sim.save(ee.schimke.composeai.simulator.PlayServicesData.Move.DEVICE));
    java.io.File dir = java.nio.file.Files.createTempDirectory("snapshot").toFile();
    java.nio.file.Files.write(
        new java.io.File(dir, ee.schimke.composeai.simulator.PlayServicesData.FILE_NAME).toPath(),
        saved.toString().getBytes(StandardCharsets.UTF_8));
    try {
      // Without a fixture, the new simulator has the key back.
      ee.schimke.composeai.simulator.PlayServicesDataAccess.reset();
      ee.schimke.composeai.simulator.PlayServicesDataAccess.restoreFrom(dir);
      RestoreCredentialSim kept = RestoreCredentialSim.installForTest(Runnable::run);
      kept.restoreThenConfigure();
      assertTrue(kept.command(new JSONObject()).getJSONObject("packages").has(PKG));

      // A fixture's clear wins over the restored key.
      ee.schimke.composeai.simulator.PlayServicesDataAccess.reset();
      ee.schimke.composeai.simulator.PlayServicesDataAccess.restoreFrom(dir);
      ee.schimke.composeai.simulator.LaunchState.load(
          new JSONObject()
              .put("schema", "android-simulator-state/v1")
              .put(
                  "restoreCredential",
                  new JSONObject().put("action", "clear").put("package", PKG)));
      RestoreCredentialSim cleared = RestoreCredentialSim.installForTest(Runnable::run);
      cleared.restoreThenConfigure();
      assertFalse(cleared.command(new JSONObject()).getJSONObject("packages").has(PKG));
    } finally {
      ee.schimke.composeai.simulator.LaunchState.reset();
      ee.schimke.composeai.simulator.PlayServicesDataAccess.reset();
    }
  }

  @Test
  public void theHttpFetcherReadsTheFileAndDoesNotFollowARedirect() throws Exception {
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
    byte[] body = statements(PKG, DEBUG, AssetLinks.GET_LOGIN_CREDS).toString().getBytes(StandardCharsets.UTF_8);
    server.createContext(
        "/.well-known/assetlinks.json",
        exchange -> {
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.createContext(
        "/moved",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "/.well-known/assetlinks.json");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      AssetLinks.Response ok = AssetLinks.HTTP.fetch(base + "/.well-known/assetlinks.json");
      assertEquals(200, ok.status);
      assertEquals("application/json", ok.contentType);
      assertEquals(PKG, new JSONArray(ok.body).getJSONObject(0).getJSONObject("target").getString("package_name"));
      AssetLinks.Response moved = AssetLinks.HTTP.fetch(base + "/moved");
      assertEquals(302, moved.status);
      assertEquals("/.well-known/assetlinks.json", moved.location);
      assertNull(moved.body);
    } finally {
      server.stop(0);
    }
  }
}
