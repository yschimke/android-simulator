package ee.schimke.composeai.simulator.apksim.play.signin;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.*;

import android.app.Application;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Restore Credentials: the one key an app leaves with Block Store, which signs it in on the user's next phone without a
 * question. IRestoreCredentialService, whose answers and errors are those of Play services 26.48.
 */
final class RestoreKeys extends GmsBinder {
  private static final String PACKAGE = "com.google.android.gms.auth.blockstore.restorecredential.internal.";
  private static final String BUNDLE = "androidx.credentials.BUNDLE_KEY_";
  private static final String KEY = "restoreKey";
  private static final String TAKEN = "restoreKeyTaken";
  private static final int DISCONNECTED = 20;
  private static final int INTERNAL_FAILURE = 40201;
  private static final int FIDO_FAILURE = 40202;
  private static final int LARGEST_BLOB = 16 * 1024;

  /** A request that Play services drops the connection on. */
  private static final class Disconnected extends Exception {}

  RestoreKeys() {
    super(PACKAGE + "IRestoreCredentialService", List.of(
        "auth_get_restore_credential", "auth_create_restore_credential", "auth_clear_restore_credential"));
  }

  /** Gives a new installation the key of {@code -Dapksim.google.restoreKey}, once: before the app starts, as on a new phone. */
  static void install(Application app) {
    String given = System.getProperty("apksim.google.restoreKey");
    if (given == null || GoogleAccounts.store(app).contains(TAKEN)) return;
    try {
      take(app, given);
      GoogleAccounts.store(app).edit().putBoolean(TAKEN, true).apply();
    } catch (JSONException | IllegalArgumentException e) {
      System.err.println("[apksim] apksim.google.restoreKey is not a restore key: " + e.getMessage());
    }
  }

  private static void take(Application app, String exported) throws JSONException {
    JSONObject given = new JSONObject(new String(WebAuthn.bytes(exported), StandardCharsets.UTF_8));
    for (String part : List.of("id", "rpId", "userId", "privateKey")) given.getString(part);
    save(app, given);
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    Fields request = readArgument(data);
    Bundle asked = request == null ? null : request.bundle(1, null);
    IBinder callback = data.readStrongBinder();
    Application app = SignIn.app();
    switch (code) {
      case 2 -> answer(callback, "Get", () -> sign(app, json(asked, "GET")));
      case 3 -> answer(callback, "Create", () -> make(app, json(asked, "CREATE")));
      case 4 -> {
        GoogleAccounts.store(app).edit().remove(KEY).apply();
        send(callback, PACKAGE + "IClearRestoreCredentialCallback", 1, p -> {
          status(p, STATUS_SUCCESS, null);
          p.writeInt(1);  // also when there was none
        });
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  private static String json(Bundle asked, String verb) {
    String json = asked == null ? null : asked.getString(BUNDLE + verb + "_RESTORE_CREDENTIAL_REQUEST");
    return json == null ? "" : json;
  }

  private interface Work {
    /** The answer's JSON, null for no key. */
    String run() throws JSONException, GeneralSecurityException, Disconnected;
  }

  private static void answer(IBinder callback, String verb, Work work) {
    int status = STATUS_SUCCESS;
    String message = null;
    Bundle out = new Bundle();
    try {
      String json = work.run();
      if (json != null) out.putString(BUNDLE + verb.toUpperCase(Locale.ROOT) + "_RESTORE_CREDENTIAL_RESPONSE", json);
    } catch (Disconnected e) {
      status = DISCONNECTED;
      message = "The connection to Google Play services was lost due to service disconnection.";
    } catch (JSONException | IllegalArgumentException e) {
      System.err.println("[apksim] Restore Credentials: refused, " + e.getMessage());
      status = FIDO_FAILURE;
      message = "RESTORE_CREDENTIAL_FIDO_FAILURE";
    } catch (GeneralSecurityException e) {
      status = INTERNAL_FAILURE;
      message = e.toString();
    }
    int code = status;
    String said = message;
    send(callback, PACKAGE + "I" + verb + "RestoreCredentialCallback", 1, p -> {
      status(p, code, said);
      p.writeInt(1);  // an empty one when it failed: the client's callback does not take null
      int response = beginSafeParcel(p);
      writeParcelableField(p, 1, o -> out.writeToParcel(o, 0));
      finishSafeParcel(p, response);
    });
  }

  private static void status(Parcel p, int code, String message) {
    p.writeInt(1);
    writeStatus(p, code, message, null);
  }

  /** The app's new key, instead of the one before. */
  private static String make(Application app, String request) throws JSONException, GeneralSecurityException, Disconnected {
    JSONObject asked = new JSONObject(request);
    JSONObject blob = blob(asked);
    JSONObject extensions = new JSONObject();
    if (blob != null) {
      if (blob.has("read") || blob.has("write")) throw new IllegalArgumentException("largeBlob reads or writes in a create");
      Object support = blob.opt("support");
      if (support == null || support.equals("preferred") || support.equals("required")) {
        extensions.put("largeBlob", new JSONObject().put("supported", true));
      }
    }
    JSONObject rp = asked.optJSONObject("rp");
    String rpId = rp == null ? "" : rp.optString("id");
    if (rpId.isEmpty()) throw new Disconnected();
    String user = asked.getJSONObject("user").getString("id");
    String challenge = asked.optString("challenge");
    if (challenge.isEmpty()) throw new Disconnected();
    byte[] userId = WebAuthn.bytes(user);
    if (userId.length == 0 || userId.length > 64) throw new IllegalArgumentException("user.id has " + userId.length + " bytes");
    KeyPair pair = WebAuthn.newKey();
    String id = WebAuthn.newId();
    save(app, new JSONObject().put("id", id).put("rpId", rpId).put("userId", WebAuthn.base64(userId))
        .put("privateKey", WebAuthn.base64(pair.getPrivate().getEncoded())));
    return WebAuthn.registration(WebAuthn.Keeper.BLOCK_STORE, id, pair, rpId, challenge, extensions, caller(app));
  }

  private static String sign(Application app, String request) throws JSONException, GeneralSecurityException, Disconnected {
    JSONObject key = saved(app);
    if (key == null) return null;
    JSONObject asked = new JSONObject(request);
    if (asked.optString("challenge").isEmpty()) throw new Disconnected();
    JSONObject blob = blob(asked);
    JSONObject extensions = new JSONObject();
    if (blob != null && blob.has("write")) {
      byte[] written = blob.get("write") instanceof String text ? WebAuthn.bytes(text.replaceAll("\\s", "")) : null;
      if (written == null || written.length > LARGEST_BLOB || Boolean.TRUE.equals(blob.opt("read"))) {
        throw new IllegalArgumentException("largeBlob writes up to " + LARGEST_BLOB + " bytes in base64url, and does not read at once");
      }
      JSONArray allowed = asked.optJSONArray("allowCredentials");
      if (allowed != null && allowed.length() > 1) throw new IllegalArgumentException("largeBlob writes for more than one of allowCredentials");
      save(app, key.put("blob", WebAuthn.base64(written)));
      extensions.put("largeBlob", new JSONObject().put("written", true));
    } else if (blob != null && Boolean.TRUE.equals(blob.opt("read"))) {
      String held = key.optString("blob", null);
      extensions.put("largeBlob", new JSONObject().put("blob", held).put("read", held));  // (null is left out)
    }
    return WebAuthn.assertion(WebAuthn.Keeper.BLOCK_STORE, key.getString("id"), WebAuthn.bytes(key.getString("privateKey")),
        key.getString("userId"), key.getString("rpId"), asked.getString("challenge"), extensions, caller(app));
  }

  private static JSONObject blob(JSONObject asked) {
    JSONObject extensions = asked.optJSONObject("extensions");
    return extensions == null ? null : extensions.optJSONObject("largeBlob");
  }

  private static WebAuthn.Caller caller(Application app) {
    return new WebAuthn.Caller(Passkeys.origin(app), null, null);
  }

  private static void save(Application app, JSONObject key) {
    GoogleAccounts.store(app).edit().putString(KEY, key.toString()).apply();
  }

  private static JSONObject saved(Application app) throws JSONException {
    String json = GoogleAccounts.store(app).getString(KEY, null);
    return json == null ? null : new JSONObject(json);
  }

  /**
   * {@code google restore-key}: the key the app has left; {@code export} for a word that {@code import} takes on another
   * phone, or after the app's data is gone; {@code clear}. Null for anything else.
   */
  static String command(Application app, List<String> a) {
    try {
      JSONObject key = saved(app);
      if (a.isEmpty()) {
        if (key == null) return "restore-key=none";
        return "restore-key=" + key.getString("id") + " rp-id=" + key.getString("rpId") + " user-id=" + key.getString("userId")
            + " blob=" + WebAuthn.bytes(key.optString("blob")).length;
      }
      if (a.equals(List.of("export"))) {
        if (key == null) return "error: the app has left no restore key";
        return WebAuthn.base64(key.toString().getBytes(StandardCharsets.UTF_8));
      }
      if (a.equals(List.of("clear"))) {
        GoogleAccounts.store(app).edit().remove(KEY).apply();
        return "ok";
      }
      if (a.size() != 2 || !a.get(0).equals("import")) return null;
      take(app, a.get(1));
      return "ok";
    } catch (JSONException | IllegalArgumentException e) {
      return "error: not a restore key: " + e.getMessage();
    }
  }
}
