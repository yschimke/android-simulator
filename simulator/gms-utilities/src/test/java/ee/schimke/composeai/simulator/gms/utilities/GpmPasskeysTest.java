package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Google Password Manager's passkey responses, against what Play services 26.48.32 returned on an
 * Android 37.2 emulator for the same requests.
 */
public class GpmPasskeysTest {

  private static final String PKG = "ee.schimke.probe";
  private static final String ACCOUNT = "simulator@example.com";
  private static final String ORIGIN = "android:apk-key-hash:BqSnv_uYY9k5cE5cCL7UBsrulCsmBXmvx_3sDuoRFHM";

  private static String b64(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static byte[] unb64(String text) {
    return Base64.getUrlDecoder().decode(text);
  }

  private static JSONObject createRequest(String user) throws Exception {
    return new JSONObject()
        .put("challenge", b64("create".getBytes(StandardCharsets.UTF_8)))
        .put("rp", new JSONObject().put("id", "sim.coo.ee").put("name", "Sim"))
        .put(
            "user",
            new JSONObject()
                .put("id", b64(user.getBytes(StandardCharsets.UTF_8)))
                .put("name", user + "@sim.coo.ee")
                .put("displayName", user))
        .put(
            "pubKeyCredParams",
            new JSONArray().put(new JSONObject().put("type", "public-key").put("alg", -7)))
        .put(
            "authenticatorSelection",
            new JSONObject().put("residentKey", "required").put("userVerification", "discouraged"));
  }

  private static JSONObject getRequest() throws Exception {
    return new JSONObject()
        .put("challenge", b64("get".getBytes(StandardCharsets.UTF_8)))
        .put("rpId", "sim.coo.ee");
  }

  /** The attested authenticator data inside a registration's {@code attestationObject}. */
  private static byte[] attestedAuthData(JSONObject registration) throws Exception {
    byte[] attestation = unb64(registration.getJSONObject("response").getString("attestationObject"));
    String text = new String(attestation, StandardCharsets.ISO_8859_1);
    int at = text.indexOf("authData") + "authData".length();
    int length = attestation[at] == 0x58 ? attestation[at + 1] & 0xff : -1;
    assertTrue("authData is a short byte string", length > 0);
    return Arrays.copyOfRange(attestation, at + 2, at + 2 + length);
  }

  @Test
  public void aRegistrationLooksAsGooglePasswordManagersDoes() throws Exception {
    GpmPasskeys keys = new GpmPasskeys();
    JSONObject registration =
        new JSONObject(keys.register(PKG, ORIGIN, createRequest("alice").toString(), ACCOUNT));
    assertEquals("public-key", registration.getString("type"));
    assertEquals("platform", registration.getString("authenticatorAttachment"));
    assertEquals(16, unb64(registration.getString("id")).length);
    assertEquals(registration.getString("id"), registration.getString("rawId"));
    assertEquals(0, registration.getJSONObject("clientExtensionResults").length());

    JSONObject response = registration.getJSONObject("response");
    assertEquals(-7, response.getInt("publicKeyAlgorithm"));
    assertEquals("[\"internal\",\"hybrid\"]", response.getJSONArray("transports").toString());
    assertEquals(91, unb64(response.getString("publicKey")).length);
    JSONObject client = new JSONObject(new String(unb64(response.getString("clientDataJSON")), StandardCharsets.UTF_8));
    assertEquals("webauthn.create", client.getString("type"));
    assertEquals(ORIGIN, client.getString("origin"));
    assertEquals(PKG, client.getString("androidPackageName"));

    byte[] authData = attestedAuthData(registration);
    assertArrayEquals(authData, unb64(response.getString("authenticatorData")));
    assertArrayEquals(
        MessageDigest.getInstance("SHA-256").digest("sim.coo.ee".getBytes(StandardCharsets.UTF_8)),
        Arrays.copyOf(authData, 32));
    assertEquals("UP UV BE BS AT, whatever userVerification asked", 0x5d, authData[32] & 0xff);
    assertArrayEquals("sign counter 0", new byte[4], Arrays.copyOfRange(authData, 33, 37));
    assertArrayEquals(GpmPasskeys.AAGUID, Arrays.copyOfRange(authData, 37, 53));
  }

  @Test
  public void credPropsReportsADiscoverableKey() throws Exception {
    JSONObject request = createRequest("alice").put("extensions", new JSONObject().put("credProps", true));
    JSONObject registration = new JSONObject(new GpmPasskeys().register(PKG, ORIGIN, request.toString(), ACCOUNT));
    assertEquals(
        "{\"credProps\":{\"rk\":true}}", registration.getJSONObject("clientExtensionResults").toString());
  }

  @Test
  public void anAssertionVerifiesWithTheRegisteredKey() throws Exception {
    GpmPasskeys keys = new GpmPasskeys();
    JSONObject registration =
        new JSONObject(keys.register(PKG, ORIGIN, createRequest("alice").toString(), ACCOUNT));
    PublicKey publicKey =
        KeyFactory.getInstance("EC")
            .generatePublic(
                new X509EncodedKeySpec(unb64(registration.getJSONObject("response").getString("publicKey"))));

    GpmPasskeys.Passkey key = keys.key(registration.getString("id"));
    JSONObject assertion = new JSONObject(GpmPasskeys.assertion(key, PKG, ORIGIN, getRequest().toString()));
    JSONObject response = assertion.getJSONObject("response");
    assertEquals(b64("alice".getBytes(StandardCharsets.UTF_8)), response.getString("userHandle"));
    assertEquals(0, assertion.getJSONObject("clientExtensionResults").length());
    byte[] authData = unb64(response.getString("authenticatorData"));
    assertEquals("UP UV BE BS", 0x1d, authData[32] & 0xff);
    assertArrayEquals(new byte[4], Arrays.copyOfRange(authData, 33, 37));
    byte[] clientData = unb64(response.getString("clientDataJSON"));
    JSONObject client = new JSONObject(new String(clientData, StandardCharsets.UTF_8));
    assertEquals("webauthn.get", client.getString("type"));
    assertEquals(PKG, client.getString("androidPackageName"));

    Signature verify = Signature.getInstance("SHA256withECDSA");
    verify.initVerify(publicKey);
    verify.update(authData);
    verify.update(MessageDigest.getInstance("SHA-256").digest(clientData));
    assertTrue(verify.verify(unb64(response.getString("signature"))));
  }

  @Test
  public void candidatesAreTheRpIdsNarrowedByAllowCredentials() throws Exception {
    GpmPasskeys keys = new GpmPasskeys();
    String alice = new JSONObject(keys.register(PKG, ORIGIN, createRequest("alice").toString(), ACCOUNT)).getString("id");
    String bob = new JSONObject(keys.register(PKG, ORIGIN, createRequest("bob").toString(), ACCOUNT)).getString("id");
    JSONObject other = createRequest("carol");
    other.getJSONObject("rp").put("id", "other.example");
    keys.register(PKG, ORIGIN, other.toString(), ACCOUNT);

    assertEquals(2, keys.candidates(getRequest().toString(), ACCOUNT).size());
    JSONObject onlyBob =
        getRequest()
            .put(
                "allowCredentials",
                new JSONArray().put(new JSONObject().put("type", "public-key").put("id", bob)));
    assertEquals(bob, keys.candidates(onlyBob.toString(), ACCOUNT).get(0).credentialId);
    assertEquals(1, keys.candidates(onlyBob.toString(), ACCOUNT).size());
    assertTrue(GpmPasskeys.namesCredentials(onlyBob.toString()));
    assertFalse(GpmPasskeys.namesCredentials(getRequest().toString()));

    JSONObject excluding =
        createRequest("dave")
            .put(
                "excludeCredentials",
                new JSONArray().put(new JSONObject().put("type", "public-key").put("id", alice)));
    assertTrue(keys.excluded(excluding.toString(), ACCOUNT));
    excluding.getJSONObject("rp").put("id", "other.example");
    assertFalse("Another relying party's key isn't excluded", keys.excluded(excluding.toString(), ACCOUNT));
  }

  @Test
  public void onlyTheAccountThatSavedAKeyCanUseIt() throws Exception {
    GpmPasskeys keys = new GpmPasskeys();
    String alice = new JSONObject(keys.register(PKG, ORIGIN, createRequest("alice").toString(), ACCOUNT)).getString("id");
    String other = "other@example.com";
    assertEquals(0, keys.candidates(getRequest().toString(), other).size());
    assertEquals("Signed out", 0, keys.candidates(getRequest().toString(), null).size());
    JSONObject excluding =
        createRequest("dave")
            .put(
                "excludeCredentials",
                new JSONArray().put(new JSONObject().put("type", "public-key").put("id", alice)));
    assertFalse(keys.excluded(excluding.toString(), other));
    // The same user in another account is a key of its own, not a replacement.
    keys.register(PKG, ORIGIN, createRequest("alice").toString(), other);
    assertEquals(alice, keys.candidates(getRequest().toString(), ACCOUNT).get(0).credentialId);
    assertEquals(1, keys.candidates(getRequest().toString(), other).size());
    assertEquals(ACCOUNT, keys.key(alice).account);
  }

  @Test
  public void theSameUserIsReplacedAndKeysMoveWithTheAccount() throws Exception {
    GpmPasskeys keys = new GpmPasskeys();
    String first = new JSONObject(keys.register(PKG, ORIGIN, createRequest("alice").toString(), ACCOUNT)).getString("id");
    String second = new JSONObject(keys.register(PKG, ORIGIN, createRequest("alice").toString(), ACCOUNT)).getString("id");
    assertNull("Replaced", keys.key(first));
    assertEquals(1, keys.candidates(getRequest().toString(), ACCOUNT).size());

    GpmPasskeys restored = new GpmPasskeys();
    restored.load(keys.save());
    GpmPasskeys.Passkey key = restored.key(second);
    assertEquals("alice@sim.coo.ee", key.userName);
    assertEquals(PKG, key.creator);
    assertFalse(restored.describe().toString().contains("privateKey"));
    assertTrue(restored.delete(second));
    assertEquals(0, restored.candidates(getRequest().toString(), ACCOUNT).size());
  }

  @Test
  public void withoutEs256NothingIsMadeOrReplaced() throws Exception {
    GpmPasskeys keys = new GpmPasskeys();
    String alice = new JSONObject(keys.register(PKG, ORIGIN, createRequest("alice").toString(), ACCOUNT)).getString("id");
    JSONObject rsaOnly =
        createRequest("alice")
            .put("pubKeyCredParams", new JSONArray().put(new JSONObject().put("type", "public-key").put("alg", -257)));
    try {
      keys.register(PKG, ORIGIN, rsaOnly.toString(), ACCOUNT);
      throw new AssertionError("RS256 only");
    } catch (IllegalArgumentException expected) {
      assertEquals("None of the algorithms are supported to generate keys", expected.getMessage());
    }
    assertEquals("The working key stays", alice, keys.candidates(getRequest().toString(), ACCOUNT).get(0).credentialId);
  }
}
