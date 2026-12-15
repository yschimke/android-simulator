package ee.schimke.composeai.simulator.gms.utilities;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The WebAuthn side of Restore Credentials, with nothing of Android's so it is tested on a plain
 * JVM: a restore key is a discoverable P-256 credential, one per app, that Play services creates
 * from a {@code PublicKeyCredentialCreationOptions} JSON and signs assertions with. The responses
 * are real: a server can verify the attestation's public key and each assertion's signature, and
 * the assertion's {@code userHandle} is the {@code user.id} the app created it with.
 *
 * <p>The WebAuthn Level 3 {@code largeBlob} extension, as Play services 26.48.32 answers it for a
 * restore key (checked on an emulator): a create with {@code extensions.largeBlob} and no {@code
 * support}, or {@code support} {@code preferred} or {@code required}, reports {@code
 * clientExtensionResults.largeBlob.supported: true}. Every key holds up to {@value
 * #MAX_LARGE_BLOB_BYTES} bytes, whatever its create asked: a get with {@code largeBlob.write}
 * (base64url, as {@code android.util.Base64} decodes it) stores them ({@code written: true}), and
 * one with {@code largeBlob.read} returns them under both {@code blob} and {@code read}. The blob
 * lives in the key, so it moves, and is deleted, with it.
 */
final class RestoreKeys {

  private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder B64URL_DECODE = Base64.getUrlDecoder();
  private static final SecureRandom random = new SecureRandom();

  /** A created restore key, as Play services keeps it. */
  static final class Key {
    final String credentialId;
    final String rpId;
    final String userId;
    final String userName;
    final String displayName;
    final boolean cloudBackup;
    final String privateKey;
    final String publicKey;
    int signCount;
    /**
     * Whether the create reported {@code largeBlob} support. Play services writes to any key, so
     * this is only what the create answered.
     */
    final boolean largeBlobSupported;
    /** The {@code largeBlob} written last, unpadded base64url; null for none. */
    String largeBlob;

    Key(
        String credentialId,
        String rpId,
        String userId,
        String userName,
        String displayName,
        boolean cloudBackup,
        String privateKey,
        String publicKey,
        int signCount,
        boolean largeBlobSupported,
        String largeBlob) {
      this.credentialId = credentialId;
      this.rpId = rpId;
      this.userId = userId;
      this.userName = userName;
      this.displayName = displayName;
      this.cloudBackup = cloudBackup;
      this.privateKey = privateKey;
      this.publicKey = publicKey;
      this.signCount = signCount;
      this.largeBlobSupported = largeBlobSupported;
      this.largeBlob = largeBlob;
    }

    /** The {@code largeBlob}'s size in bytes, 0 for none. */
    int largeBlobBytes() {
      return largeBlob == null ? 0 : B64URL_DECODE.decode(largeBlob).length;
    }

    JSONObject toJson() throws JSONException {
      return new JSONObject()
          .put("credentialId", credentialId)
          .put("rpId", rpId)
          .put("userId", userId)
          .put("userName", userName)
          .put("displayName", displayName)
          .put("cloudBackup", cloudBackup)
          .put("privateKey", privateKey)
          .put("publicKey", publicKey)
          .put("signCount", signCount)
          .put("largeBlobSupported", largeBlobSupported)
          .put("largeBlob", largeBlob == null ? JSONObject.NULL : largeBlob);
    }

    static Key fromJson(JSONObject json) throws JSONException {
      return new Key(
          json.getString("credentialId"),
          json.getString("rpId"),
          json.getString("userId"),
          json.optString("userName", ""),
          json.optString("displayName", ""),
          json.optBoolean("cloudBackup", false),
          json.getString("privateKey"),
          json.getString("publicKey"),
          json.optInt("signCount", 0),
          json.optBoolean("largeBlobSupported", false),
          json.isNull("largeBlob") ? null : json.optString("largeBlob", null));
    }
  }

  /** A create's result: the key to keep and the registration response JSON for the app. */
  static final class Created {
    final Key key;
    final String responseJson;

    Created(Key key, String responseJson) {
      this.key = key;
      this.responseJson = responseJson;
    }
  }

  /**
   * Creates a key from [requestJson] (a WebAuthn creation options JSON, as {@code
   * CreateRestoreCredentialRequest} carries it). [origin] is the app's {@code
   * android:apk-key-hash:} origin. Throws {@link IllegalArgumentException} for a request that does
   * not follow the spec (no {@code user.id}, no {@code challenge}, no {@code rp.id}), which Play
   * services reports as {@code RESTORE_CREDENTIAL_FIDO_FAILURE}, as it does a {@code largeBlob}
   * {@code read} or {@code write} (an assertion's, not a create's). A request with no {@code
   * rp.id} or no {@code challenge} throws {@link Disconnected}: Play services 26.48 drops the
   * connection on one. [largeBlob] is whether Play services answers the {@code largeBlob}
   * extension (26.43 and later); an older one ignores it.
   */
  static Created create(String requestJson, boolean cloudBackup, String origin, boolean largeBlob)
      throws GeneralSecurityException, JSONException {
    JSONObject request = parse(requestJson);
    JSONObject largeBlobInput = largeBlob ? largeBlobInput(request) : null;
    if (largeBlobInput != null && (largeBlobInput.has("read") || largeBlobInput.has("write"))) {
      throw new IllegalArgumentException(
          "largeBlob read and write are not allowed in a create, only support");
    }
    // No support at all reads as supported; a value Play services doesn't know gets no result.
    Object support = largeBlobInput == null ? null : largeBlobInput.opt("support");
    boolean largeBlobSupported =
        largeBlobInput != null
            && (support == null || "preferred".equals(support) || "required".equals(support));
    JSONObject rp = request.optJSONObject("rp");
    JSONObject user = request.optJSONObject("user");
    String challenge = request.optString("challenge", "");
    if (rp == null || rp.optString("id", "").isEmpty()) throw new Disconnected("no rp.id");
    if (user == null || user.optString("id", "").isEmpty()) {
      throw new IllegalArgumentException("user.id must be defined in requestJson");
    }
    if (challenge.isEmpty()) throw new Disconnected("no challenge");
    byte[] userId = decode(user.getString("id"), "user.id");
    if (userId.length == 0 || userId.length > 64) {
      throw new IllegalArgumentException("user.id must be 1 to 64 bytes, not " + userId.length);
    }

    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"), random);
    KeyPair pair = generator.generateKeyPair();
    byte[] credentialId = new byte[16];
    random.nextBytes(credentialId);
    String rpId = rp.getString("id");
    Key key =
        new Key(
            B64URL.encodeToString(credentialId),
            rpId,
            B64URL.encodeToString(userId),
            user.optString("name", ""),
            user.optString("displayName", ""),
            cloudBackup,
            Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()),
            Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()),
            0,
            largeBlobSupported,
            null);

    byte[] cose = coseKey((ECPublicKey) pair.getPublic());
    ByteArrayOutputStream attested = new ByteArrayOutputStream();
    attested.write(new byte[16], 0, 16); // AAGUID: none, as a "none" attestation has.
    attested.write(credentialId.length >> 8);
    attested.write(credentialId.length & 0xff);
    attested.write(credentialId, 0, credentialId.length);
    attested.write(cose, 0, cose.length);
    byte[] authData = authenticatorData(rpId, FLAG_AT | FLAGS, 0, attested);

    Map<Object, Object> attestation = new LinkedHashMap<>();
    attestation.put("fmt", "none");
    attestation.put("attStmt", new LinkedHashMap<>());
    attestation.put("authData", authData);
    byte[] clientData = clientData("webauthn.create", challenge, origin);

    JSONObject response =
        new JSONObject()
            .put("clientDataJSON", B64URL.encodeToString(clientData))
            .put("attestationObject", B64URL.encodeToString(Cbor.encode(attestation)))
            .put("transports", new JSONArray().put("internal").put("hybrid"))
            .put("publicKeyAlgorithm", -7)
            .put("publicKey", B64URL.encodeToString(pair.getPublic().getEncoded()));
    String json =
        new JSONObject()
            .put("id", key.credentialId)
            .put("rawId", key.credentialId)
            .put("type", "public-key")
            .put("authenticatorAttachment", "platform")
            .put("response", response)
            .put(
                "clientExtensionResults",
                largeBlobSupported
                    ? new JSONObject().put("largeBlob", new JSONObject().put("supported", true))
                    : new JSONObject())
            .toString();
    return new Created(key, json);
  }

  /**
   * An assertion of [key] for [requestJson] (a WebAuthn request options JSON, as {@code
   * GetRestoreCredentialOption} carries it): the authentication response JSON, its {@code
   * userHandle} the key's {@code user.id}. As Play services 26.48 does, the key answers whatever
   * {@code rpId} the request names, and its sign counter stays 0. A request with no {@code
   * challenge} throws {@link Disconnected}.
   *
   * <p>With [largeBlob] (Play services 26.43 and later), a {@code largeBlob.write} stores its bytes
   * in the key, whatever its create asked ({@code written: true}; an empty one stores an empty
   * blob), and a {@code largeBlob.read: true} returns them under {@code blob} and {@code read}
   * (neither when none was written). A request Play services rejects throws {@link
   * IllegalArgumentException}: {@code read} with {@code write}, a {@code write} that is not
   * base64url of at most {@value #MAX_LARGE_BLOB_BYTES} bytes, or a {@code write} naming more than
   * one credential in {@code allowCredentials}.
   */
  static String assert_(Key key, String requestJson, String origin, boolean largeBlob)
      throws GeneralSecurityException, JSONException {
    JSONObject request = parse(requestJson);
    String challenge = request.optString("challenge", "");
    if (challenge.isEmpty()) throw new Disconnected("no challenge");
    JSONObject largeBlobInput = largeBlob ? largeBlobInput(request) : null;
    String write = null;
    boolean read = false;
    if (largeBlobInput != null) {
      read = Boolean.TRUE.equals(largeBlobInput.opt("read"));
      if (largeBlobInput.has("write")) {
        if (read) throw new IllegalArgumentException("largeBlob read and write in one request");
        write = largeBlobWrite(largeBlobInput.opt("write"));
        JSONArray allowCredentials = request.optJSONArray("allowCredentials");
        if (allowCredentials != null && allowCredentials.length() > 1) {
          throw new IllegalArgumentException(
              "a largeBlob write names at most one credential in allowCredentials, not "
                  + allowCredentials.length());
        }
      }
    }
    JSONObject largeBlobOutput = null;
    if (write != null) {
      key.largeBlob = write;
      largeBlobOutput = new JSONObject().put("written", true);
    } else if (read) {
      largeBlobOutput = new JSONObject();
      if (key.largeBlob != null) largeBlobOutput.put("blob", key.largeBlob).put("read", key.largeBlob);
    }
    byte[] authData = authenticatorData(key.rpId, FLAGS, 0, null);
    byte[] clientData = clientData("webauthn.get", challenge, origin);

    PrivateKey privateKey =
        KeyFactory.getInstance("EC")
            .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key.privateKey)));
    Signature signature = Signature.getInstance("SHA256withECDSA");
    signature.initSign(privateKey);
    signature.update(authData);
    signature.update(sha256(clientData));

    JSONObject response =
        new JSONObject()
            .put("clientDataJSON", B64URL.encodeToString(clientData))
            .put("authenticatorData", B64URL.encodeToString(authData))
            .put("signature", B64URL.encodeToString(signature.sign()))
            .put("userHandle", key.userId);
    JSONObject extensionResults = new JSONObject();
    if (largeBlobOutput != null) extensionResults.put("largeBlob", largeBlobOutput);
    return new JSONObject()
        .put("id", key.credentialId)
        .put("rawId", key.credentialId)
        .put("type", "public-key")
        .put("authenticatorAttachment", "platform")
        .put("response", response)
        .put("clientExtensionResults", extensionResults)
        .toString();
  }

  /** The most a {@code largeBlob} holds: 16 KiB, as Play services allows a restore key. */
  static final int MAX_LARGE_BLOB_BYTES = 16 * 1024;

  /**
   * Base64url as {@code android.util.Base64.decode(URL_SAFE)} takes it once whitespace is dropped:
   * no {@code +} or {@code /}, and {@code =} only as the padding of a whole last quantum.
   */
  private static final java.util.regex.Pattern BASE64URL =
      java.util.regex.Pattern.compile("[A-Za-z0-9_-]*|(?:[A-Za-z0-9_-]{4})*[A-Za-z0-9_-]{2}(?:==|[A-Za-z0-9_-]=)");

  /** A request's {@code extensions.largeBlob}, or null without one. */
  private static JSONObject largeBlobInput(JSONObject request) {
    JSONObject extensions = request.optJSONObject("extensions");
    return extensions == null ? null : extensions.optJSONObject("largeBlob");
  }

  /**
   * A {@code largeBlob.write} value, checked as Play services checks it: base64url, padded or not,
   * with line breaks and spaces ignored. Returns it unpadded, as a later read gives it back.
   */
  private static String largeBlobWrite(Object value) {
    if (!(value instanceof String)) {
      throw new IllegalArgumentException("largeBlob write is a base64url string");
    }
    String text = ((String) value).replaceAll("[ \\t\\r\\n]", "");
    // Unpadded, a length of 1 mod 4 is no whole number of bytes.
    if (!BASE64URL.matcher(text).matches() || (!text.endsWith("=") && text.length() % 4 == 1)) {
      throw new IllegalArgumentException("largeBlob write is not base64url");
    }
    text = text.replace("=", "");
    int bytes = B64URL_DECODE.decode(text).length;
    if (bytes > MAX_LARGE_BLOB_BYTES) {
      throw new IllegalArgumentException(
          "largeBlob write is " + bytes + " bytes, more than " + MAX_LARGE_BLOB_BYTES);
    }
    return text;
  }

  /** WebAuthn's origin for an Android app: its signing certificate's SHA-256, base64url. */
  static String apkKeyHashOrigin(byte[] signingCertificate) throws GeneralSecurityException {
    if (signingCertificate == null) return "android:apk-key-hash:";
    return "android:apk-key-hash:" + B64URL.encodeToString(sha256(signingCertificate));
  }

  // --- WebAuthn encodings -----------------------------------------------------------------------

  static final int FLAG_UP = 0x01;
  static final int FLAG_BE = 0x08;
  static final int FLAG_BS = 0x10;
  static final int FLAG_AT = 0x40;

  /**
   * The flags Play services 26.48 sets on a restore key's authenticator data, cloud or device
   * transfer only: user presence and backup eligibility (UP, BE), never user verification or
   * backed up (UV, BS).
   */
  private static final int FLAGS = FLAG_UP | FLAG_BE;

  /**
   * A request Play services 26.48 drops the connection on (status 20), rather than failing it as a
   * FIDO request: a create with no {@code rp.id} or {@code challenge}, a get with no {@code
   * challenge}.
   */
  static final class Disconnected extends RuntimeException {
    Disconnected(String reason) {
      super(reason);
    }
  }

  static byte[] authenticatorData(
      String rpId, int flags, int signCount, ByteArrayOutputStream attested)
      throws GeneralSecurityException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] rpIdHash = sha256(rpId.getBytes(StandardCharsets.UTF_8));
    out.write(rpIdHash, 0, rpIdHash.length);
    out.write(flags);
    out.write(signCount >>> 24);
    out.write(signCount >>> 16);
    out.write(signCount >>> 8);
    out.write(signCount);
    if (attested != null) {
      byte[] bytes = attested.toByteArray();
      out.write(bytes, 0, bytes.length);
    }
    return out.toByteArray();
  }

  /**
   * A passkey's {@code clientDataJSON}: as {@link #clientData}, plus {@code androidPackageName},
   * which Google Password Manager adds for an app's call.
   */
  static byte[] clientData(String type, String challenge, String origin, String packageName)
      throws JSONException {
    return new JSONObject()
        .put("type", type)
        .put("challenge", challenge)
        .put("origin", origin)
        .put("androidPackageName", packageName)
        .toString()
        .getBytes(StandardCharsets.UTF_8);
  }

  static byte[] clientData(String type, String challenge, String origin)
      throws JSONException {
    return new JSONObject()
        .put("type", type)
        .put("challenge", challenge)
        .put("origin", origin)
        .toString()
        .getBytes(StandardCharsets.UTF_8);
  }

  /** The COSE_Key of a P-256 public key: kty EC2, alg ES256, crv P-256, x, y. */
  static byte[] coseKey(ECPublicKey key) {
    Map<Object, Object> cose = new LinkedHashMap<>();
    cose.put(1, 2);
    cose.put(3, -7);
    cose.put(-1, 1);
    cose.put(-2, unsigned32(key.getW().getAffineX()));
    cose.put(-3, unsigned32(key.getW().getAffineY()));
    return Cbor.encode(cose);
  }

  private static byte[] unsigned32(BigInteger value) {
    byte[] raw = value.toByteArray();
    byte[] out = new byte[32];
    int copy = Math.min(raw.length, 32);
    System.arraycopy(raw, raw.length - copy, out, 32 - copy, copy);
    return out;
  }

  static byte[] sha256(byte[] bytes) throws GeneralSecurityException {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }

  static JSONObject parse(String json) {
    if (json == null || json.trim().isEmpty()) {
      throw new IllegalArgumentException("requestJson must not be empty");
    }
    try {
      return new JSONObject(json);
    } catch (JSONException e) {
      throw new IllegalArgumentException("requestJson is not JSON: " + e.getMessage());
    }
  }

  static byte[] decode(String base64url, String what) {
    try {
      return B64URL_DECODE.decode(base64url);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(what + " is not base64url");
    }
  }

  /** The little of CBOR (RFC 8949) WebAuthn needs: ints, byte and text strings, maps. */
  static final class Cbor {
    static byte[] encode(Object value) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      write(out, value);
      return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, Object value) {
      if (value instanceof Integer || value instanceof Long) {
        long n = ((Number) value).longValue();
        if (n >= 0) head(out, 0, n);
        else head(out, 1, -1 - n);
      } else if (value instanceof byte[]) {
        byte[] bytes = (byte[]) value;
        head(out, 2, bytes.length);
        out.write(bytes, 0, bytes.length);
      } else if (value instanceof String) {
        byte[] bytes = ((String) value).getBytes(StandardCharsets.UTF_8);
        head(out, 3, bytes.length);
        out.write(bytes, 0, bytes.length);
      } else if (value instanceof Map) {
        Map<?, ?> map = (Map<?, ?>) value;
        head(out, 5, map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          write(out, entry.getKey());
          write(out, entry.getValue());
        }
      } else {
        throw new IllegalArgumentException("not encodable: " + value);
      }
    }

    private static void head(ByteArrayOutputStream out, int major, long n) {
      int type = major << 5;
      if (n < 24) {
        out.write(type | (int) n);
      } else if (n < 0x100) {
        out.write(type | 24);
        out.write((int) n);
      } else if (n < 0x10000) {
        out.write(type | 25);
        out.write((int) (n >> 8));
        out.write((int) n);
      } else {
        out.write(type | 26);
        for (int shift = 24; shift >= 0; shift -= 8) out.write((int) (n >> shift));
      }
    }
  }

  private RestoreKeys() {}
}
