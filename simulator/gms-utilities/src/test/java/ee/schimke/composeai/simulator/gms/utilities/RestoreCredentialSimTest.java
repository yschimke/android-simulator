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
    assertEquals("Backed up to the cloud: BE and BS", 0x19, authData[32] & 0xff);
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
  public void aRequestForAnotherRelyingPartyFindsNoCredential() throws Exception {
    sim.create("com.example", createJson(), true, ORIGIN);
    String other = new JSONObject(getJson()).put("rpId", "staging.example.com").toString();
    RestoreCredentialSim.Outcome got = sim.get("com.example", other, ORIGIN);
    assertEquals(0, got.status);
    assertNull(got.json);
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
    assertEquals(RestoreCredentialSim.STATUS_FIDO_FAILURE, sim.create("com.example", json, false, ORIGIN).status);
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
