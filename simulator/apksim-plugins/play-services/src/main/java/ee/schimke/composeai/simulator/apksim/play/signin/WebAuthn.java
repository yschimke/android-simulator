package ee.schimke.composeai.simulator.apksim.play.signin;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** WebAuthn's side of a passkey or a restore key: a P-256 key and the answers a server can verify, as Play services writes them. */
final class WebAuthn {
  /** Set in the flags of a registration, whose data has the key too. */
  private static final int WITH_KEY = 0x40;
  private static final SecureRandom RANDOM = new SecureRandom();

  /** What keeps the key: its AAGUID, and its flags, of which the last bit is that the user is there. */
  enum Keeper {
    /** Verifies the user, and has backed up the key. */
    PASSWORD_MANAGER("ea9b8d664d011d213ce4b6b48cb575d4", 0x1d),
    /** Restore Credentials: asks nobody. */
    BLOCK_STORE("00000000000000000000000000000000", 0x09);

    private final byte[] id;
    private final int flags;

    Keeper(String id, int flags) {
      this.id = HexFormat.of().parseHex(id);
      this.flags = flags;
    }
  }

  /** Who asks: {@code hash} is of the client data a browser made itself, null for an app; {@code pkg} may be null. */
  record Caller(String origin, String pkg, byte[] hash) {
    private String clientData(String type, String challenge) throws JSONException {
      return new JSONObject().put("type", type).put("challenge", challenge).put("origin", origin)
          .put("androidPackageName", pkg).toString();
    }
  }

  private WebAuthn() {}

  static KeyPair newKey() throws GeneralSecurityException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
    return generator.generateKeyPair();
  }

  static String newId() {
    byte[] id = new byte[16];
    RANDOM.nextBytes(id);
    return base64(id);
  }

  /** The answer to a registration: the new key's public half. */
  static String registration(
      Keeper keeper, String id, KeyPair pair, String rpId, String challenge, JSONObject extensions, Caller caller)
      throws GeneralSecurityException, JSONException {
    byte[] rawId = bytes(id);
    ByteArrayOutputStream data = authenticatorData(rpId, keeper.flags | WITH_KEY);
    data.writeBytes(keeper.id);
    data.write(0);
    data.write(rawId.length);
    data.writeBytes(rawId);
    data.writeBytes(cose((ECPublicKey) pair.getPublic()));
    JSONObject response = new JSONObject()
        .put("clientDataJSON", base64(caller.clientData("webauthn.create", challenge).getBytes(StandardCharsets.UTF_8)))
        .put("attestationObject", base64(attestation(data.toByteArray())))
        .put("transports", new JSONArray().put("internal").put("hybrid"))
        .put("publicKeyAlgorithm", -7)
        .put("publicKey", base64(pair.getPublic().getEncoded()));
    if (keeper == Keeper.PASSWORD_MANAGER) response.put("authenticatorData", base64(data.toByteArray()));
    return answer(id, response, extensions);
  }

  /** The answer to a sign-in: {@code challenge} signed with {@code privateKey} (PKCS #8). */
  static String assertion(Keeper keeper, String id, byte[] privateKey, String userId, String rpId, String challenge,
      JSONObject extensions, Caller caller)
      throws GeneralSecurityException, JSONException {
    byte[] data = authenticatorData(rpId, keeper.flags).toByteArray();
    byte[] clientData = caller.clientData("webauthn.get", challenge).getBytes(StandardCharsets.UTF_8);
    Signature signature = Signature.getInstance("SHA256withECDSA");
    signature.initSign(KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(privateKey)));
    signature.update(data);
    signature.update(caller.hash() != null ? caller.hash() : sha256(clientData));
    return answer(id, new JSONObject()
        .put("clientDataJSON", base64(clientData))
        .put("authenticatorData", base64(data))
        .put("signature", base64(signature.sign()))
        .put("userHandle", userId), extensions);
  }

  private static String answer(String id, JSONObject response, JSONObject extensions) throws JSONException {
    return new JSONObject().put("rawId", id).put("authenticatorAttachment", "platform").put("type", "public-key")
        .put("id", id).put("response", response).put("clientExtensionResults", extensions).toString();
  }

  private static ByteArrayOutputStream authenticatorData(String rpId, int flags) throws GeneralSecurityException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(sha256(rpId.getBytes(StandardCharsets.UTF_8)));
    out.write(flags);
    out.writeBytes(new byte[4]);  // the counter, which stays 0
    return out;
  }

  // The two structures of a registration that are CBOR.

  /** {"fmt": "none", "attStmt": {}, "authData": data} */
  private static byte[] attestation(byte[] data) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0xa3);
    text(out, "fmt");
    text(out, "none");
    text(out, "attStmt");
    out.write(0xa0);
    text(out, "authData");
    out.write(0x58);  // bytes, and their number in one: it is always 148
    out.write(data.length);
    out.writeBytes(data);
    return out.toByteArray();
  }

  private static void text(ByteArrayOutputStream out, String text) {
    out.write(0x60 | text.length());
    out.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
  }

  /** {1: 2 (EC), 3: -7 (ES256), -1: 1 (P-256), -2: x, -3: y} */
  private static byte[] cose(ECPublicKey key) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(new byte[] {(byte) 0xa5, 0x01, 0x02, 0x03, 0x26, 0x20, 0x01, 0x21, 0x58, 32});
    out.writeBytes(coordinate(key.getW().getAffineX()));
    out.writeBytes(new byte[] {0x22, 0x58, 32});
    out.writeBytes(coordinate(key.getW().getAffineY()));
    return out.toByteArray();
  }

  private static byte[] coordinate(BigInteger value) {
    byte[] raw = value.toByteArray();  // may have a sign byte more, or be shorter
    byte[] out = new byte[32];
    int n = Math.min(raw.length, 32);
    System.arraycopy(raw, raw.length - n, out, 32 - n, n);
    return out;
  }

  static byte[] sha256(byte[] bytes) throws GeneralSecurityException {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }

  static String base64(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  static byte[] bytes(String base64) {
    return Base64.getUrlDecoder().decode(base64);
  }
}
