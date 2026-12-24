package ee.schimke.composeai.simulator.apksim.play.signin;

import android.app.Application;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import ee.schimke.composeai.simulator.apksim.play.signin.GoogleAccounts.Account;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The passkeys in Google Password Manager: real keys, each of the Google account it was saved to, so a server verifies
 * what an app sends it. They are kept with the app's data. The errors are those of Play services 26.48.
 */
final class Passkeys {
  private static final String KEY = "passkey:";

  /** A request that ends with one of WebAuthn's errors, by its name in AndroidX. */
  static final class DomError extends Exception {
    final String type;

    DomError(String type, String message) {
      super(message);
      this.type = type;
    }
  }

  record Key(String id, String rpId, String userId, String user, String account, String privateKey, String publicKey, long at) {
    private String json() throws JSONException {
      return new JSONObject().put("id", id).put("rpId", rpId).put("userId", userId).put("user", user)
          .put("account", account).put("privateKey", privateKey).put("publicKey", publicKey).put("at", at).toString();
    }

    private static Key of(String json) {
      try {
        JSONObject o = new JSONObject(json);
        return new Key(o.getString("id"), o.getString("rpId"), o.getString("userId"), o.getString("user"),
            o.getString("account"), o.getString("privateKey"), o.getString("publicKey"), o.getLong("at"));
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private static final Set<String> TOLD = new HashSet<>();

  private Passkeys() {}

  /** Those of the device's account, the first one if it has several, in the order they were made. */
  static List<Key> all(Application app) {
    List<Account> accounts = GoogleAccounts.onDevice();
    String account = accounts.isEmpty() ? null : accounts.get(0).email();
    List<Key> out = new ArrayList<>();
    GoogleAccounts.store(app).getAll().forEach((name, value) -> {
      if (!name.startsWith(KEY)) return;
      Key key = Key.of(String.valueOf(value));
      if (key.account().equals(account)) out.add(key);
    });
    out.sort(Comparator.comparingLong(Key::at));
    return out;
  }

  /** Those that a sign-in ({@code PublicKeyCredentialRequestOptions}) may use. */
  static List<Key> offered(Application app, String request) {
    try {
      JSONObject asked = new JSONObject(request);
      Set<String> allowed = ids(asked.optJSONArray("allowCredentials"));
      return all(app).stream().filter(k -> k.rpId().equals(asked.optString("rpId")))
          .filter(k -> allowed.isEmpty() || allowed.contains(k.id())).toList();
    } catch (JSONException e) {
      return List.of();
    }
  }

  /** Makes the key of {@code PublicKeyCredentialCreationOptions} and answers for the server. */
  static String register(Application app, String request, WebAuthn.Caller caller) throws DomError {
    try {
      JSONObject asked = new JSONObject(request);
      String rpId = asked.getJSONObject("rp").getString("id");
      JSONObject user = asked.getJSONObject("user");
      String userId = WebAuthn.base64(WebAuthn.bytes(user.getString("id")));
      String challenge = asked.getString("challenge");
      JSONArray kinds = asked.optJSONArray("pubKeyCredParams");
      boolean known = kinds == null || kinds.length() == 0;
      for (int i = 0; !known && i < kinds.length(); i++) known = kinds.getJSONObject(i).optInt("alg") == -7;
      if (!known) throw new DomError("NOT_SUPPORTED", "None of the algorithms are supported to generate keys");
      List<Account> accounts = GoogleAccounts.onDevice();
      if (accounts.isEmpty()) throw new DomError("NOT_ALLOWED", "User canceled the request");
      String account = accounts.get(0).email();
      Set<String> excluded = ids(asked.optJSONArray("excludeCredentials"));
      for (Key k : all(app)) {
        if (k.rpId().equals(rpId) && excluded.contains(k.id())) {
          throw new DomError("INVALID_STATE", "One of the excluded credentials exists on the local device.");
        }
      }
      KeyPair pair = WebAuthn.newKey();
      Key key = save(app, rpId, userId, user.optString("name"), account, pair);
      JSONObject wanted = asked.optJSONObject("extensions");
      JSONObject extensions = new JSONObject();
      if (wanted != null && wanted.optBoolean("credProps")) extensions.put("credProps", new JSONObject().put("rk", true));
      told(rpId);
      return WebAuthn.registration(WebAuthn.Keeper.PASSWORD_MANAGER, key.id(), pair, rpId, challenge, extensions, caller);
    } catch (JSONException | IllegalArgumentException e) {
      throw new DomError("DATA", "RP ID cannot be validated.");  // whatever is missing
    } catch (GeneralSecurityException e) {
      throw new DomError("UNKNOWN", e.toString());
    }
  }

  static String sign(Key key, String request, WebAuthn.Caller caller) throws DomError {
    try {
      told(key.rpId());
      return WebAuthn.assertion(WebAuthn.Keeper.PASSWORD_MANAGER, key.id(), WebAuthn.bytes(key.privateKey()), key.userId(), key.rpId(),
          new JSONObject(request).getString("challenge"), new JSONObject(), caller);
    } catch (JSONException | GeneralSecurityException e) {
      throw new DomError("UNKNOWN", e.toString());
    }
  }

  /** Saved instead of the one that the same user had there. */
  private static Key save(Application app, String rpId, String userId, String user, String account, KeyPair pair)
      throws JSONException {
    List<Key> known = all(app);
    long at = known.isEmpty() ? 0 : known.get(known.size() - 1).at() + 1;
    Key key = new Key(WebAuthn.newId(), rpId, userId, user, account, WebAuthn.base64(pair.getPrivate().getEncoded()),
        WebAuthn.base64(pair.getPublic().getEncoded()), at);
    SharedPreferences.Editor edit = GoogleAccounts.store(app).edit();
    for (Key old : known) {
      if (old.rpId().equals(rpId) && old.userId().equals(userId)) edit.remove(KEY + old.id());
    }
    edit.putString(KEY + key.id(), key.json()).apply();
    return key;
  }

  /** {@code google passkeys}: what there is, {@code add RP_ID USER [USER_ID]} as if made on another phone, {@code clear}. */
  static String command(Application app, List<String> a) {
    if (a.isEmpty()) return "passkeys=" + all(app).stream().map(Passkeys::text).toList();
    if (a.equals(List.of("clear"))) {
      SharedPreferences.Editor edit = GoogleAccounts.store(app).edit();
      for (Key key : all(app)) edit.remove(KEY + key.id());
      edit.apply();
      return "ok";
    }
    if (!a.get(0).equals("add") || a.size() < 3 || a.size() > 4) return null;
    List<Account> accounts = GoogleAccounts.onDevice();
    if (accounts.isEmpty()) return "error: no account on the device to save a passkey to";
    try {
      String userId = a.size() < 4 ? WebAuthn.newId() : WebAuthn.base64(WebAuthn.bytes(a.get(3)));
      Key key = save(app, a.get(1), userId, a.get(2), accounts.get(0).email(), WebAuthn.newKey());
      return "ok " + text(key) + " public-key=" + key.publicKey();
    } catch (IllegalArgumentException notBase64) {
      return "error: the user id is not base64url: " + a.get(3);
    } catch (GeneralSecurityException | JSONException e) {
      return "error: " + e;
    }
  }

  private static String text(Key k) {
    return k.user() + "@" + k.rpId() + " id=" + k.id() + " user-id=" + k.userId();
  }

  /** WebAuthn's name for the app: the certificate it is signed with. */
  static String origin(Application app) {
    try {
      PackageInfo p = app.getPackageManager().getPackageInfo(app.getPackageName(),
          PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES);
      Signature[] signers = p.signingInfo != null ? p.signingInfo.getApkContentsSigners() : p.signatures;
      byte[] certificate = signers == null || signers.length == 0 ? new byte[0] : signers[0].toByteArray();
      return "android:apk-key-hash:" + WebAuthn.base64(WebAuthn.sha256(certificate));
    } catch (PackageManager.NameNotFoundException | GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Whether a sign-in names the passkeys it takes. */
  static boolean named(String request) {
    try {
      return !ids(new JSONObject(request).optJSONArray("allowCredentials")).isEmpty();
    } catch (JSONException e) {
      return false;
    }
  }

  private static Set<String> ids(JSONArray credentials) {
    Set<String> out = new HashSet<>();
    for (int i = 0; credentials != null && i < credentials.length(); i++) {
      JSONObject credential = credentials.optJSONObject(i);
      if (credential != null) out.add(credential.optString("id"));
    }
    return out;
  }

  private static void told(String rpId) {
    synchronized (TOLD) {
      if (!TOLD.add(rpId)) return;
    }
    System.err.println("[apksim] Passkeys: a device refuses unless https://" + rpId
        + "/.well-known/assetlinks.json names the app; not checked here");
  }
}
