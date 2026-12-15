package ee.schimke.composeai.simulator.gms.utilities;

import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Google Password Manager's passkeys, the WebAuthn side: the keys it holds for the device's Google
 * account and the registration and assertion responses it returns, as Play services 26.48.32 does
 * on an Android 37.2 emulator.
 *
 * <ul>
 *   <li>A registration has a 16-byte credential id, a P-256 key (ES256), {@code none} attestation
 *       with GPM's AAGUID {@code ea9b8d66-4d01-1d21-3ce4-b6b48cb575d4}, flags UP UV BE BS AT
 *       ({@code 0x5d}) whatever {@code userVerification} asked, a sign counter of 0, and the
 *       response's {@code authenticatorData}, {@code publicKey}, {@code publicKeyAlgorithm} -7 and
 *       {@code transports} {@code ["internal","hybrid"]}.
 *   <li>An assertion has flags UP UV BE BS ({@code 0x1d}), a sign counter of 0, and the key's
 *       {@code user.id} as {@code userHandle}.
 *   <li>Both {@code clientDataJSON}s carry the app's {@code android:apk-key-hash:} origin and
 *       {@code androidPackageName}.
 *   <li>{@code credProps: true} answers {@code {"credProps":{"rk":true}}}; otherwise {@code
 *       clientExtensionResults} is empty.
 * </ul>
 *
 * <p>Passkeys are the Google account's, not the app's: each key belongs to the account that saved
 * it, and only that account's keys are offered, excluded or used, so removing or switching the
 * device's account takes its passkeys out of reach. {@code pm clear} and an uninstall keep them, and
 * every way an app's data moves takes them (a new phone signed in to the same account has them).
 * One key per account, {@code rp.id} and {@code user.id}: a new registration for the same user
 * replaces it.
 *
 * <p>Plain Java and org.json: the Android side (the calling app's certificate, asset links, the
 * sheets) is {@link PasskeySim}'s.
 */
final class GpmPasskeys {

  /** Google Password Manager's AAGUID, as its registrations carry it. */
  static final byte[] AAGUID = hex("ea9b8d664d011d213ce4b6b48cb575d4");

  static final int FLAG_UV = 0x04;
  /** A registration's flags: UP, UV, BE, BS and AT. */
  static final int FLAGS_CREATE =
      RestoreKeys.FLAG_UP | FLAG_UV | RestoreKeys.FLAG_BE | RestoreKeys.FLAG_BS | RestoreKeys.FLAG_AT;
  /** An assertion's flags: UP, UV, BE and BS. */
  static final int FLAGS_GET = RestoreKeys.FLAG_UP | FLAG_UV | RestoreKeys.FLAG_BE | RestoreKeys.FLAG_BS;

  private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
  private static final SecureRandom random = new SecureRandom();

  /** One saved passkey. */
  static final class Passkey {
    final String credentialId;
    final String rpId;
    final String userId;
    final String userName;
    final String displayName;
    /** PKCS#8, standard base64. */
    final String privateKey;
    /** SubjectPublicKeyInfo, standard base64. */
    final String publicKey;
    /** The app that created it. */
    final String creator;
    /** The Google account it is saved to: "" for none. */
    final String account;

    Passkey(
        String credentialId,
        String rpId,
        String userId,
        String userName,
        String displayName,
        String privateKey,
        String publicKey,
        String creator,
        String account) {
      this.credentialId = credentialId;
      this.rpId = rpId;
      this.userId = userId;
      this.userName = userName;
      this.displayName = displayName;
      this.privateKey = privateKey;
      this.publicKey = publicKey;
      this.creator = creator;
      this.account = account == null ? "" : account;
    }

    JSONObject toJson() throws JSONException {
      return new JSONObject()
          .put("credentialId", credentialId)
          .put("rpId", rpId)
          .put("userId", userId)
          .put("userName", userName)
          .put("displayName", displayName)
          .put("privateKey", privateKey)
          .put("publicKey", publicKey)
          .put("creator", creator)
          .put("account", account);
    }

    /**
     * What the state and the sheets show: the public key (SPKI, base64url, for a test server to
     * check assertions with), never the private one.
     */
    JSONObject describe() throws JSONException {
      return new JSONObject()
          .put("credentialId", credentialId)
          .put("rpId", rpId)
          .put("userId", userId)
          .put("publicKey", B64URL.encodeToString(Base64.getDecoder().decode(publicKey)))
          .put("userName", userName)
          .put("displayName", displayName)
          .put("creator", creator)
          .put("account", account);
    }

    static Passkey fromJson(JSONObject json) throws JSONException {
      return new Passkey(
          json.getString("credentialId"),
          json.getString("rpId"),
          json.getString("userId"),
          json.optString("userName", ""),
          json.optString("displayName", ""),
          json.getString("privateKey"),
          json.getString("publicKey"),
          json.optString("creator", ""),
          json.optString("account", ""));
    }
  }

  /** Keyed by credential id, in the order they were saved. */
  private final Map<String, Passkey> keys = new LinkedHashMap<>();

  /** The request's {@code rp.id}, or null. */
  static String rpIdOfCreate(String requestJson) {
    JSONObject rp = RestoreKeys.parse(requestJson).optJSONObject("rp");
    String id = rp == null ? "" : rp.optString("id", "");
    return id.isEmpty() ? null : id;
  }

  /** A get request's {@code rpId}, or null. */
  static String rpIdOfGet(String requestJson) {
    String id = RestoreKeys.parse(requestJson).optString("rpId", "");
    return id.isEmpty() ? null : id;
  }

  /** The create request's user, for the sheet: {@code name} and {@code displayName}. */
  static JSONObject user(String requestJson) throws JSONException {
    JSONObject user = RestoreKeys.parse(requestJson).optJSONObject("user");
    return new JSONObject()
        .put("name", user == null ? "" : user.optString("name", ""))
        .put("displayName", user == null ? "" : user.optString("displayName", ""));
  }

  /**
   * Whether a key the create request's {@code excludeCredentials} names is saved for its rp.id in
   * [account].
   */
  synchronized boolean excluded(String requestJson, String account) {
    JSONObject request = RestoreKeys.parse(requestJson);
    String rpId = rpIdOfCreate(requestJson);
    JSONArray exclude = request.optJSONArray("excludeCredentials");
    if (exclude == null || rpId == null) return false;
    for (int i = 0; i < exclude.length(); i++) {
      JSONObject entry = exclude.optJSONObject(i);
      Passkey key = entry == null ? null : keys.get(entry.optString("id"));
      if (key != null && key.rpId.equals(rpId) && key.account.equals(nonNull(account))) return true;
    }
    return false;
  }

  /**
   * Saves a passkey to [account] for [requestJson] (a WebAuthn creation options JSON) made by the
   * app [pkg], whose origin is [origin]: the registration response JSON. Throws {@link
   * IllegalArgumentException} for a request with no {@code rp.id}, {@code user.id} or {@code
   * challenge}.
   */
  synchronized String register(String pkg, String origin, String requestJson, String account)
      throws GeneralSecurityException, JSONException {
    return register(pkg, origin, requestJson, account, false);
  }

  /**
   * As {@link #register(String, String, String, String)}; [hybrid] answers as a phone reached
   * through the QR code: {@code authenticatorAttachment} {@code cross-platform}.
   */
  synchronized String register(
      String pkg, String origin, String requestJson, String account, boolean hybrid)
      throws GeneralSecurityException, JSONException {
    JSONObject request = RestoreKeys.parse(requestJson);
    String rpId = rpIdOfCreate(requestJson);
    JSONObject user = request.optJSONObject("user");
    String challenge = request.optString("challenge", "");
    if (rpId == null) throw new IllegalArgumentException("rp.id must be defined in requestJson");
    if (user == null || user.optString("id", "").isEmpty()) {
      throw new IllegalArgumentException("user.id must be defined in requestJson");
    }
    if (challenge.isEmpty()) throw new IllegalArgumentException("challenge must be defined");
    if (!supportsEs256(request)) {
      // Before any key is made or replaced: GPM makes only ES256 keys.
      throw new IllegalArgumentException("None of the algorithms are supported to generate keys");
    }
    byte[] userId = RestoreKeys.decode(user.getString("id"), "user.id");

    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"), random);
    KeyPair pair = generator.generateKeyPair();
    byte[] credentialId = new byte[16];
    random.nextBytes(credentialId);
    Passkey key =
        new Passkey(
            B64URL.encodeToString(credentialId),
            rpId,
            B64URL.encodeToString(userId),
            user.optString("name", ""),
            user.optString("displayName", ""),
            Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()),
            Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()),
            pkg,
            account);
    // The same user on the same relying party, in the same account: the new key replaces the old.
    keys.values()
        .removeIf(
            old ->
                old.rpId.equals(rpId)
                    && old.userId.equals(key.userId)
                    && old.account.equals(key.account));
    keys.put(key.credentialId, key);

    byte[] cose = RestoreKeys.coseKey((ECPublicKey) pair.getPublic());
    ByteArrayOutputStream attested = new ByteArrayOutputStream();
    attested.write(AAGUID, 0, AAGUID.length);
    attested.write(credentialId.length >> 8);
    attested.write(credentialId.length & 0xff);
    attested.write(credentialId, 0, credentialId.length);
    attested.write(cose, 0, cose.length);
    byte[] authData = RestoreKeys.authenticatorData(rpId, FLAGS_CREATE, 0, attested);

    Map<Object, Object> attestation = new LinkedHashMap<>();
    attestation.put("fmt", "none");
    attestation.put("attStmt", new LinkedHashMap<>());
    attestation.put("authData", authData);
    byte[] clientData = RestoreKeys.clientData("webauthn.create", challenge, origin, pkg);

    JSONObject response =
        new JSONObject()
            .put("clientDataJSON", B64URL.encodeToString(clientData))
            .put("attestationObject", B64URL.encodeToString(RestoreKeys.Cbor.encode(attestation)))
            .put("authenticatorData", B64URL.encodeToString(authData))
            .put("transports", new JSONArray().put("internal").put("hybrid"))
            .put("publicKeyAlgorithm", -7)
            .put("publicKey", B64URL.encodeToString(pair.getPublic().getEncoded()));
    JSONObject extensions = new JSONObject();
    JSONObject asked = request.optJSONObject("extensions");
    if (asked != null && Boolean.TRUE.equals(asked.opt("credProps"))) {
      extensions.put("credProps", new JSONObject().put("rk", true));
    }
    return new JSONObject()
        .put("rawId", key.credentialId)
        .put("authenticatorAttachment", hybrid ? "cross-platform" : "platform")
        .put("type", "public-key")
        .put("id", key.credentialId)
        .put("response", response)
        .put("clientExtensionResults", extensions)
        .toString();
  }

  /**
   * The saved passkeys a get request may use: [account]'s for its {@code rpId}, narrowed to its
   * {@code allowCredentials} when it names any.
   */
  synchronized List<Passkey> candidates(String requestJson, String account) {
    JSONObject request = RestoreKeys.parse(requestJson);
    String rpId = rpIdOfGet(requestJson);
    List<Passkey> out = new ArrayList<>();
    if (rpId == null) return out;
    JSONArray allow = request.optJSONArray("allowCredentials");
    List<String> allowed = new ArrayList<>();
    if (allow != null) {
      for (int i = 0; i < allow.length(); i++) {
        JSONObject entry = allow.optJSONObject(i);
        if (entry != null) allowed.add(entry.optString("id"));
      }
    }
    for (Passkey key : keys.values()) {
      if (!key.rpId.equals(rpId) || !key.account.equals(nonNull(account))) continue;
      if (!allowed.isEmpty() && !allowed.contains(key.credentialId)) continue;
      out.add(key);
    }
    return out;
  }

  /** Whether {@code pubKeyCredParams} allows ES256 ({@code -7}), or names nothing. */
  static boolean supportsEs256(JSONObject request) {
    JSONArray params = request.optJSONArray("pubKeyCredParams");
    if (params == null || params.length() == 0) return true;
    for (int i = 0; i < params.length(); i++) {
      JSONObject param = params.optJSONObject(i);
      if (param != null && param.optInt("alg", 0) == -7) return true;
    }
    return false;
  }

  /** Whether the get request names credentials in {@code allowCredentials}. */
  static boolean namesCredentials(String requestJson) {
    JSONArray allow = RestoreKeys.parse(requestJson).optJSONArray("allowCredentials");
    return allow != null && allow.length() > 0;
  }

  synchronized Passkey key(String credentialId) {
    return keys.get(credentialId);
  }

  /**
   * An assertion of [key] for [requestJson] (a WebAuthn request options JSON) by the app [pkg],
   * whose origin is [origin]: the authentication response JSON.
   */
  static String assertion(Passkey key, String pkg, String origin, String requestJson)
      throws GeneralSecurityException, JSONException {
    return assertion(key, pkg, origin, requestJson, false);
  }

  /** As {@link #assertion(Passkey, String, String, String)}; [hybrid]: through the QR code. */
  static String assertion(
      Passkey key, String pkg, String origin, String requestJson, boolean hybrid)
      throws GeneralSecurityException, JSONException {
    String challenge = RestoreKeys.parse(requestJson).optString("challenge", "");
    if (challenge.isEmpty()) throw new IllegalArgumentException("challenge must be defined");
    byte[] authData = RestoreKeys.authenticatorData(key.rpId, FLAGS_GET, 0, null);
    byte[] clientData = RestoreKeys.clientData("webauthn.get", challenge, origin, pkg);
    PrivateKey privateKey =
        KeyFactory.getInstance("EC")
            .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key.privateKey)));
    Signature signature = Signature.getInstance("SHA256withECDSA");
    signature.initSign(privateKey);
    signature.update(authData);
    signature.update(RestoreKeys.sha256(clientData));
    JSONObject response =
        new JSONObject()
            .put("clientDataJSON", B64URL.encodeToString(clientData))
            .put("authenticatorData", B64URL.encodeToString(authData))
            .put("signature", B64URL.encodeToString(signature.sign()))
            .put("userHandle", key.userId);
    return new JSONObject()
        .put("rawId", key.credentialId)
        .put("authenticatorAttachment", hybrid ? "cross-platform" : "platform")
        .put("type", "public-key")
        .put("id", key.credentialId)
        .put("response", response)
        .put("clientExtensionResults", new JSONObject())
        .toString();
  }

  /**
   * Saves a passkey for [rpId] and the user [userId] (base64url; random when null) to [account],
   * as if made on another device signed in to it: the {@code passkeys} command's {@code add}.
   * Returns it.
   */
  synchronized Passkey seed(
      String rpId, String userId, String userName, String displayName, String account)
      throws GeneralSecurityException {
    if (rpId == null || rpId.isEmpty()) throw new IllegalArgumentException("a passkey needs an rpId");
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"), random);
    KeyPair pair = generator.generateKeyPair();
    byte[] credentialId = new byte[16];
    random.nextBytes(credentialId);
    String user = userId;
    if (user == null || user.isEmpty()) {
      byte[] bytes = new byte[16];
      random.nextBytes(bytes);
      user = B64URL.encodeToString(bytes);
    }
    String id = user;
    Passkey key =
        new Passkey(
            B64URL.encodeToString(credentialId),
            rpId,
            id,
            userName == null ? "" : userName,
            displayName == null ? (userName == null ? "" : userName) : displayName,
            Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()),
            Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()),
            "",
            account);
    keys.values()
        .removeIf(
            old -> old.rpId.equals(rpId) && old.userId.equals(id) && old.account.equals(key.account));
    keys.put(key.credentialId, key);
    return key;
  }

  /** Deletes [account]'s passkeys, as GPM's "Reset passkeys" does. Returns how many. */
  synchronized int reset(String account) {
    int before = keys.size();
    keys.values().removeIf(key -> key.account.equals(nonNull(account)));
    return before - keys.size();
  }

  synchronized boolean delete(String credentialId) {
    return keys.remove(credentialId) != null;
  }

  synchronized void clear() {
    keys.clear();
  }

  synchronized JSONArray describe() throws JSONException {
    JSONArray out = new JSONArray();
    for (Passkey key : keys.values()) out.put(key.describe());
    return out;
  }

  /** Every key, for {@code play-services.json}: the account's, so every move takes them. */
  synchronized JSONObject save() throws JSONException {
    JSONArray all = new JSONArray();
    for (Passkey key : keys.values()) all.put(key.toJson());
    return new JSONObject().put("passkeys", all);
  }

  synchronized void load(JSONObject saved) throws JSONException {
    keys.clear();
    JSONArray all = saved.optJSONArray("passkeys");
    if (all == null) return;
    for (int i = 0; i < all.length(); i++) {
      Passkey key = Passkey.fromJson(all.getJSONObject(i));
      keys.put(key.credentialId, key);
    }
  }

  private static String nonNull(String account) {
    return account == null ? "" : account;
  }

  private static byte[] hex(String hex) {
    byte[] out = new byte[hex.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }
}
