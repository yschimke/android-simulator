package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.PlayServicesData;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class RestoreCredentialSimTest {

  private static final String ORIGIN = "android:apk-key-hash:abc";
  private static final byte[] USER_ID = new byte[32];

  static {
    for (int i = 0; i < USER_ID.length; i++) USER_ID[i] = (byte) i;
  }

  private RestoreCredentialSim sim;

  @Before
  public void setUp() {
    sim = RestoreCredentialSim.installForTest(Runnable::run);
    BlockStoreSim.installForTest(Runnable::run);
  }

  @After
  public void tearDown() {
    RestoreCredentialSim.resetCurrent();
    BlockStoreSim.resetCurrent();
  }

  private static String b64(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static String createJson() throws Exception {
    return new JSONObject()
        .put("challenge", b64("create-challenge".getBytes(StandardCharsets.UTF_8)))
        .put("rp", new JSONObject().put("id", "example.com").put("name", "Example"))
        .put("user", new JSONObject().put("id", b64(USER_ID)).put("name", "vault"))
        .toString();
  }

  private static String getJson() throws Exception {
    return new JSONObject()
        .put("challenge", b64("get-challenge".getBytes(StandardCharsets.UTF_8)))
        .put("rpId", "example.com")
        .toString();
  }

  @Test
  public void createThenGetReturnsAVerifiableAssertionCarryingTheUserId() throws Exception {
    RestoreCredentialSim.Outcome created = sim.create("com.example", createJson(), true, ORIGIN);
    assertEquals(0, created.status);
    JSONObject registration = new JSONObject(created.json);
    assertEquals("public-key", registration.getString("type"));
    byte[] spki =
        Base64.getUrlDecoder().decode(registration.getJSONObject("response").getString("publicKey"));
    PublicKey publicKey = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));

    RestoreCredentialSim.Outcome got = sim.get("com.example", getJson(), ORIGIN);
    assertEquals(0, got.status);
    JSONObject assertion = new JSONObject(got.json);
    assertEquals(registration.getString("id"), assertion.getString("id"));
    JSONObject response = assertion.getJSONObject("response");
    assertArrayEquals(USER_ID, Base64.getUrlDecoder().decode(response.getString("userHandle")));

    byte[] authData = Base64.getUrlDecoder().decode(response.getString("authenticatorData"));
    byte[] clientData = Base64.getUrlDecoder().decode(response.getString("clientDataJSON"));
    assertArrayEquals(
        MessageDigest.getInstance("SHA-256").digest("example.com".getBytes(StandardCharsets.UTF_8)),
        Arrays.copyOf(authData, 32));
    assertEquals("UP and BE, as Play services 26.48 sets them", 0x09, authData[32] & 0xff);
    assertArrayEquals("The sign counter stays 0", new byte[4], Arrays.copyOfRange(authData, 33, 37));
    JSONObject client = new JSONObject(new String(clientData, StandardCharsets.UTF_8));
    assertEquals("webauthn.get", client.getString("type"));
    assertEquals(ORIGIN, client.getString("origin"));

    Signature verify = Signature.getInstance("SHA256withECDSA");
    verify.initVerify(publicKey);
    verify.update(authData);
    verify.update(MessageDigest.getInstance("SHA-256").digest(clientData));
    assertTrue(verify.verify(Base64.getUrlDecoder().decode(response.getString("signature"))));
  }

  @Test
  public void theFlagsAndCounterAreTheSameForEveryKeyAndCall() throws Exception {
    for (boolean cloud : new boolean[] {true, false}) {
      JSONObject registration =
          new JSONObject(sim.create("com.example", createJson(), cloud, ORIGIN).json);
      assertFalse(
          "The create response has no top-level authenticatorData",
          registration.getJSONObject("response").has("authenticatorData"));
      for (int i = 0; i < 3; i++) {
        byte[] authData =
            Base64.getUrlDecoder()
                .decode(
                    new JSONObject(sim.get("com.example", getJson(), ORIGIN).json)
                        .getJSONObject("response")
                        .getString("authenticatorData"));
        assertEquals("cloud=" + cloud, 0x09, authData[32] & 0xff);
        assertArrayEquals(new byte[4], Arrays.copyOfRange(authData, 33, 37));
      }
    }
  }

  @Test
  public void oneKeyPerAppAndNoneAfterClear() throws Exception {
    assertNull(sim.get("com.example", getJson(), ORIGIN).json);
    String first = new JSONObject(sim.create("com.example", createJson(), false, ORIGIN).json).getString("id");
    String second = new JSONObject(sim.create("com.example", createJson(), false, ORIGIN).json).getString("id");
    assertFalse(first.equals(second));
    assertEquals(second, new JSONObject(sim.get("com.example", getJson(), ORIGIN).json).getString("id"));
    assertNull("Another app has none", sim.get("com.other", getJson(), ORIGIN).json);
    assertTrue(sim.clear("com.example"));
    assertNull(sim.get("com.example", getJson(), ORIGIN).json);
  }

  @Test
  public void aRequestForAnotherRelyingPartyStillGetsTheAppsKey() throws Exception {
    sim.create("com.example", createJson(), true, ORIGIN);
    String other = new JSONObject(getJson()).put("rpId", "staging.example.com").toString();
    RestoreCredentialSim.Outcome got = sim.get("com.example", other, ORIGIN);
    assertEquals(0, got.status);
    assertNotNull("Play services 26.48 doesn't scope the key to its rp.id", got.json);
    JSONObject unscoped = new JSONObject(getJson());
    unscoped.remove("rpId");
    assertNotNull("No rpId: the app's one key", sim.get("com.example", unscoped.toString(), ORIGIN).json);
  }

  @Test
  public void cloudBackupNeedsEndToEndEncryption() throws Exception {
    BlockStoreSim.current().command(new JSONObject().put("action", "e2ee").put("available", false));
    assertEquals(
        RestoreCredentialSim.STATUS_E2EE_UNAVAILABLE,
        sim.create("com.example", createJson(), true, ORIGIN).status);
    assertEquals(0, sim.create("com.example", createJson(), false, ORIGIN).status);
  }

  @Test
  public void aRequestWithoutAUserIdIsAFidoFailure() throws Exception {
    String json = new JSONObject(createJson()).put("user", new JSONObject().put("name", "x")).toString();
    RestoreCredentialSim.Outcome outcome = sim.create("com.example", json, false, ORIGIN);
    assertEquals(RestoreCredentialSim.STATUS_FIDO_FAILURE, outcome.status);
    assertEquals("As Play services names it", "RESTORE_CREDENTIAL_FIDO_FAILURE", outcome.message);
    assertEquals("FIDO_FAILURE: user.id must be defined in requestJson", lastCall(sim).getString("outcome"));
  }

  @Test
  public void aRequestWithoutAChallengeOrRpIdDropsTheConnection() throws Exception {
    JSONObject noRpId = new JSONObject(createJson());
    noRpId.getJSONObject("rp").remove("id");
    JSONObject noChallenge = new JSONObject(createJson());
    noChallenge.remove("challenge");
    for (JSONObject json : new JSONObject[] {noRpId, noChallenge}) {
      RestoreCredentialSim.Outcome outcome = sim.create("com.example", json.toString(), false, ORIGIN);
      assertEquals(json.toString(), RestoreCredentialSim.STATUS_CONNECTION_SUSPENDED, outcome.status);
    }
    sim.create("com.example", createJson(), false, ORIGIN);
    JSONObject get = new JSONObject(getJson());
    get.remove("challenge");
    assertEquals(
        RestoreCredentialSim.STATUS_CONNECTION_SUSPENDED,
        sim.get("com.example", get.toString(), ORIGIN).status);
  }

  @Test
  public void whatMovesWithTheAppsData() throws Exception {
    sim.create("com.cloud", createJson(), true, ORIGIN);
    sim.create("com.local", createJson(), false, ORIGIN);

    JSONObject device = sim.save(PlayServicesData.Move.DEVICE);
    JSONObject d2d = sim.save(PlayServicesData.Move.DEVICE_TRANSFER);
    JSONObject cloud = sim.save(PlayServicesData.Move.CLOUD);
    JSONObject reinstall = sim.save(PlayServicesData.Move.REINSTALL);
    assertTrue(device.has("com.cloud") && device.has("com.local"));
    assertTrue(d2d.has("com.cloud") && d2d.has("com.local"));
    assertTrue(cloud.has("com.cloud"));
    assertFalse("Not backed up to the cloud", cloud.has("com.local"));
    assertEquals("An uninstall deletes the key", 0, reinstall.length());

    // A new phone restored from the cloud: the same key signs, with the same user id.
    String before = new JSONObject(sim.get("com.cloud", getJson(), ORIGIN).json).getString("id");
    RestoreCredentialSim restored = RestoreCredentialSim.installForTest(Runnable::run);
    restored.load(cloud);
    JSONObject assertion = new JSONObject(restored.get("com.cloud", getJson(), ORIGIN).json);
    assertEquals(before, assertion.getString("id"));
    assertNull(restored.get("com.local", getJson(), ORIGIN).json);
  }

  @Test
  public void clearingTheAppsDataDeletesItsKey() throws Exception {
    sim.create("com.example", createJson(), true, ORIGIN);
    sim.appDataCleared("com.example");
    assertNull(sim.get("com.example", getJson(), ORIGIN).json);
    assertNotNull(sim.command(new JSONObject()).getJSONObject("packages"));
  }

  private static String createWithLargeBlobJson(String support) throws Exception {
    JSONObject json = new JSONObject(createJson());
    json.put(
        "extensions",
        new JSONObject().put("largeBlob", new JSONObject().put("support", support)));
    return json.toString();
  }

  private static String writeJson(Object blob) throws Exception {
    return new JSONObject(getJson())
        .put("extensions", new JSONObject().put("largeBlob", new JSONObject().put("write", blob)))
        .toString();
  }

  private static String readJson() throws Exception {
    return new JSONObject(getJson())
        .put("extensions", new JSONObject().put("largeBlob", new JSONObject().put("read", true)))
        .toString();
  }

  private static JSONObject largeBlobResult(RestoreCredentialSim.Outcome outcome) throws Exception {
    assertEquals(outcome.message, 0, outcome.status);
    return new JSONObject(outcome.json)
        .getJSONObject("clientExtensionResults")
        .optJSONObject("largeBlob");
  }

  private static JSONObject lastCall(RestoreCredentialSim sim) throws Exception {
    org.json.JSONArray history = sim.command(new JSONObject()).getJSONArray("history");
    return history.getJSONObject(history.length() - 1);
  }

  @Test
  public void aLargeBlobIsWrittenThenReadBack() throws Exception {
    RestoreCredentialSim.Outcome created =
        sim.create("com.example", createWithLargeBlobJson("preferred"), true, ORIGIN);
    assertEquals(0, created.status);
    assertTrue(
        new JSONObject(created.json)
            .getJSONObject("clientExtensionResults")
            .getJSONObject("largeBlob")
            .getBoolean("supported"));
    assertEquals("created (cloud), largeBlob supported", lastCall(sim).getString("outcome"));

    assertEquals("Nothing written yet", "{}", largeBlobResult(sim.get("com.example", readJson(), ORIGIN)).toString());
    assertEquals("returned, no largeBlob", lastCall(sim).getString("outcome"));

    byte[] payload = "{\"tokens\":{\"home\":\"refresh\"}}".getBytes(StandardCharsets.UTF_8);
    assertTrue(largeBlobResult(sim.get("com.example", writeJson(b64(payload)), ORIGIN)).getBoolean("written"));
    assertEquals("returned, largeBlob written", lastCall(sim).getString("outcome"));

    JSONObject read = largeBlobResult(sim.get("com.example", readJson(), ORIGIN));
    assertArrayEquals(payload, Base64.getUrlDecoder().decode(read.getString("blob")));
    assertEquals("Play services repeats it under read", read.getString("blob"), read.getString("read"));
    assertEquals(
        "returned, largeBlob read (" + payload.length + " bytes)",
        lastCall(sim).getString("outcome"));
    JSONObject key = sim.command(new JSONObject()).getJSONObject("packages").getJSONObject("com.example");
    assertTrue(key.getBoolean("largeBlobSupported"));
    assertEquals(payload.length, key.getInt("largeBlobBytes"));

    // A plain get, as before largeBlob: no extension result, and the userHandle is unchanged.
    JSONObject plain = new JSONObject(sim.get("com.example", getJson(), ORIGIN).json);
    assertEquals(0, plain.getJSONObject("clientExtensionResults").length());
    assertArrayEquals(
        USER_ID,
        Base64.getUrlDecoder().decode(plain.getJSONObject("response").getString("userHandle")));
  }

  @Test
  public void aWriteReplacesTheBlobAndAnEmptyWriteStoresAnEmptyOne() throws Exception {
    sim.create("com.example", createWithLargeBlobJson("required"), false, ORIGIN);
    sim.get("com.example", writeJson(b64(new byte[] {1, 2, 3})), ORIGIN);
    sim.get("com.example", writeJson(b64(new byte[] {4})), ORIGIN);
    assertEquals(b64(new byte[] {4}), largeBlobResult(sim.get("com.example", readJson(), ORIGIN)).getString("blob"));
    assertTrue(largeBlobResult(sim.get("com.example", writeJson(""), ORIGIN)).getBoolean("written"));
    JSONObject read = largeBlobResult(sim.get("com.example", readJson(), ORIGIN));
    assertEquals("", read.getString("blob"));
    assertEquals("", read.getString("read"));
    assertEquals("returned, largeBlob read (0 bytes)", lastCall(sim).getString("outcome"));
  }

  @Test
  public void anyKeyHoldsABlobWhateverItsCreateAsked() throws Exception {
    JSONObject bogus = new JSONObject(createJson());
    bogus.put("extensions", new JSONObject().put("largeBlob", new JSONObject().put("support", "bogus")));
    JSONObject notAString = new JSONObject(createJson());
    notAString.put("extensions", new JSONObject().put("largeBlob", new JSONObject().put("support", true)));
    for (String create : new String[] {createJson(), bogus.toString(), notAString.toString()}) {
      RestoreCredentialSim.Outcome created = sim.create("com.example", create, true, ORIGIN);
      assertNull(
          create,
          new JSONObject(created.json).getJSONObject("clientExtensionResults").optJSONObject("largeBlob"));
      assertTrue(largeBlobResult(sim.get("com.example", writeJson(b64(new byte[] {1})), ORIGIN)).getBoolean("written"));
      assertEquals("returned, largeBlob written", lastCall(sim).getString("outcome"));
      assertEquals(b64(new byte[] {1}), largeBlobResult(sim.get("com.example", readJson(), ORIGIN)).getString("blob"));
    }
  }

  @Test
  public void anEmptyLargeBlobInACreateReadsAsSupported() throws Exception {
    JSONObject json = new JSONObject(createJson());
    json.put("extensions", new JSONObject().put("largeBlob", new JSONObject()));
    assertTrue(
        new JSONObject(sim.create("com.example", json.toString(), true, ORIGIN).json)
            .getJSONObject("clientExtensionResults")
            .getJSONObject("largeBlob")
            .getBoolean("supported"));
  }

  @Test
  public void aReadThatIsNotTrueHasNoResult() throws Exception {
    sim.create("com.example", createWithLargeBlobJson("preferred"), true, ORIGIN);
    sim.get("com.example", writeJson(b64(new byte[] {1})), ORIGIN);
    for (Object read : new Object[] {false, "yes", 1}) {
      String request =
          new JSONObject(getJson())
              .put("extensions", new JSONObject().put("largeBlob", new JSONObject().put("read", read)))
              .toString();
      assertEquals(
          String.valueOf(read),
          0,
          new JSONObject(sim.get("com.example", request, ORIGIN).json)
              .getJSONObject("clientExtensionResults")
              .length());
    }
  }

  @Test
  public void paddedAndWrappedWritesAreStoredUnpadded() throws Exception {
    sim.create("com.example", createWithLargeBlobJson("preferred"), true, ORIGIN);
    String[][] cases = {{"AQ==", "AQ"}, {"AAE=", "AAE"}, {"QUJD\n", "QUJD"}, {"QU JD", "QUJD"}};
    for (String[] c : cases) {
      assertTrue(c[0], largeBlobResult(sim.get("com.example", writeJson(c[0]), ORIGIN)).getBoolean("written"));
      assertEquals(c[0], c[1], largeBlobResult(sim.get("com.example", readJson(), ORIGIN)).getString("blob"));
    }
  }

  @Test
  public void aCreateOnlyNegotiatesSupport() throws Exception {
    JSONObject json = new JSONObject(createJson());
    json.put(
        "extensions",
        new JSONObject().put("largeBlob", new JSONObject().put("write", b64(new byte[] {1}))));
    assertEquals(
        RestoreCredentialSim.STATUS_FIDO_FAILURE,
        sim.create("com.example", json.toString(), true, ORIGIN).status);
    json.put("extensions", new JSONObject().put("largeBlob", new JSONObject().put("read", true)));
    assertEquals(
        RestoreCredentialSim.STATUS_FIDO_FAILURE,
        sim.create("com.example", json.toString(), true, ORIGIN).status);
  }

  @Test
  public void writesPlayServicesRejects() throws Exception {
    sim.create("com.example", createWithLargeBlobJson("preferred"), true, ORIGIN);
    sim.get("com.example", writeJson(b64(new byte[] {9})), ORIGIN);

    String[] rejected = {
      writeJson("ab+/"), // standard base64
      writeJson("AQ="), // padding short of a whole quantum
      writeJson("A"), // no whole byte
      writeJson("AQ==AQ"), // padding in the middle
      writeJson(JSONObject.NULL),
      writeJson(42),
      writeJson(b64(new byte[RestoreKeys.MAX_LARGE_BLOB_BYTES + 1])),
      new JSONObject(writeJson(b64(new byte[] {1})))
          .put(
              "allowCredentials",
              new org.json.JSONArray()
                  .put(new JSONObject().put("type", "public-key").put("id", "a"))
                  .put(new JSONObject().put("type", "public-key").put("id", "b")))
          .toString(),
      new JSONObject(getJson())
          .put(
              "extensions",
              new JSONObject()
                  .put(
                      "largeBlob",
                      new JSONObject().put("read", true).put("write", b64(new byte[] {1}))))
          .toString(),
    };
    for (String request : rejected) {
      RestoreCredentialSim.Outcome outcome = sim.get("com.example", request, ORIGIN);
      assertEquals(request, RestoreCredentialSim.STATUS_FIDO_FAILURE, outcome.status);
      assertEquals(request, "RESTORE_CREDENTIAL_FIDO_FAILURE", outcome.message);
    }
    assertEquals(
        "A rejected write leaves the blob as it was",
        b64(new byte[] {9}),
        largeBlobResult(sim.get("com.example", readJson(), ORIGIN)).getString("blob"));

    assertTrue(
        "16 KiB exactly fits",
        largeBlobResult(
                sim.get(
                    "com.example",
                    writeJson(b64(new byte[RestoreKeys.MAX_LARGE_BLOB_BYTES])),
                    ORIGIN))
            .getBoolean("written"));
  }

  @Test
  public void theBlobMovesAndIsClearedWithItsKey() throws Exception {
    byte[] payload = {7, 7, 7};
    sim.create("com.cloud", createWithLargeBlobJson("preferred"), true, ORIGIN);
    sim.get("com.cloud", writeJson(b64(payload)), ORIGIN);
    sim.create("com.local", createWithLargeBlobJson("preferred"), false, ORIGIN);
    sim.get("com.local", writeJson(b64(payload)), ORIGIN);

    RestoreCredentialSim restored = RestoreCredentialSim.installForTest(Runnable::run);
    restored.load(sim.save(PlayServicesData.Move.CLOUD));
    assertArrayEquals(
        payload,
        Base64.getUrlDecoder()
            .decode(largeBlobResult(restored.get("com.cloud", readJson(), ORIGIN)).getString("blob")));
    assertNull("Not backed up to the cloud", restored.get("com.local", readJson(), ORIGIN).json);
    restored.load(sim.save(PlayServicesData.Move.DEVICE_TRANSFER));
    assertTrue(largeBlobResult(restored.get("com.local", readJson(), ORIGIN)).has("blob"));

    assertTrue(restored.clear("com.cloud"));
    assertNull(restored.get("com.cloud", readJson(), ORIGIN).json);
    restored.create("com.cloud", createWithLargeBlobJson("preferred"), true, ORIGIN);
    assertFalse(
        "A new key starts with no blob",
        largeBlobResult(restored.get("com.cloud", readJson(), ORIGIN)).has("blob"));
  }

  @Test
  public void anOlderPlayServicesIgnoresTheExtension() throws Exception {
    assertTrue(sim.command(new JSONObject()).getBoolean("largeBlob"));
    assertFalse(sim.command(new JSONObject().put("largeBlob", false)).getBoolean("largeBlob"));

    RestoreCredentialSim.Outcome created =
        sim.create("com.example", createWithLargeBlobJson("required"), true, ORIGIN);
    assertEquals(0, created.status);
    assertNull(
        new JSONObject(created.json).getJSONObject("clientExtensionResults").optJSONObject("largeBlob"));
    assertNull(largeBlobResult(sim.get("com.example", writeJson(b64(new byte[] {1})), ORIGIN)));
    assertNull(largeBlobResult(sim.get("com.example", readJson(), ORIGIN)));
    assertEquals(
        "Not even validated", 0, sim.get("com.example", writeJson("not base64!"), ORIGIN).status);
  }

  @Test(expected = IllegalArgumentException.class)
  public void theLargeBlobSwitchIsABoolean() throws Exception {
    sim.command(new JSONObject().put("largeBlob", "no"));
  }

  @Test
  public void aKeySavedBeforeLargeBlobLoads() throws Exception {
    sim.create("com.example", createJson(), true, ORIGIN);
    JSONObject saved = sim.save(PlayServicesData.Move.DEVICE);
    JSONObject key = saved.getJSONObject("com.example");
    key.remove("largeBlobSupported");
    key.remove("largeBlob");
    RestoreCredentialSim restored = RestoreCredentialSim.installForTest(Runnable::run);
    restored.load(saved);
    assertFalse(largeBlobResult(restored.get("com.example", readJson(), ORIGIN)).has("blob"));
  }

  @Test
  public void blockStoreKeepsOnlyCloudEntriesForACloudRestore() throws Exception {
    BlockStoreSim blockStore = BlockStoreSim.current();
    blockStore.putBytes("com.example", "cloud", new byte[] {1}, true);
    blockStore.putBytes("com.example", "local", new byte[] {2}, false);
    JSONObject cloud = blockStore.save(PlayServicesData.Move.CLOUD);
    JSONObject d2d = blockStore.save(PlayServicesData.Move.DEVICE_TRANSFER);

    BlockStoreSim restored = BlockStoreSim.installForTest(Runnable::run);
    restored.load(cloud);
    assertArrayEquals(new byte[] {1}, restored.getBytes("com.example", "cloud"));
    assertNull(restored.getBytes("com.example", "local"));
    restored.load(d2d);
    assertArrayEquals(new byte[] {2}, restored.getBytes("com.example", "local"));

    blockStore.command(new JSONObject().put("action", "e2ee").put("available", false));
    assertEquals("No E2EE, no cloud backup", 0, blockStore.save(PlayServicesData.Move.CLOUD).length());
  }
}
