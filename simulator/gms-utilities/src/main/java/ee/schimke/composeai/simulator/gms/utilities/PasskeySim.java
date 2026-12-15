package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import ee.schimke.composeai.simulator.Credentials;
import ee.schimke.composeai.simulator.LaunchState;
import ee.schimke.composeai.simulator.PlayServicesData;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Google Password Manager as Credential Manager's passkey provider, installed as {@link
 * Credentials#passkeys}: {@link GpmPasskeys} holds the keys, and this side knows the calling app
 * (its signing certificate, so its {@code android:apk-key-hash:} origin) and checks the relying
 * party's Digital Asset Links, which a passkey always needs: an {@code rp.id} whose {@code
 * assetlinks.json} doesn't name the app with its certificate gets "RP ID cannot be validated." on a
 * create and no passkeys on a get.
 *
 * <p>Each passkey is saved to the device's Google account at the time ({@code auth}), and only the
 * current account's are offered or used: an {@code auth} {@code removeAccount}, a sign-out or a
 * switch to another account takes them out of reach, and signing back in brings them back.
 *
 * <p>The {@code passkeys} command: without arguments, the saved passkeys (never their keys) and
 * the asset-links copies; {@code assetLinks} (an {@code rp.id} → statement list map, {@code null}
 * removing one) supplies {@code assetlinks.json} copies read instead of the network, as
 * {@code --asset-links-file} does; {@code delete} (a credential id) or {@code clear} removes
 * passkeys, as the Google Password Manager settings do.
 */
public final class PasskeySim implements Credentials.Passkeys {

  /** The {@code play-services.json} store's name. */
  static final String STORE = "passkeys";

  private static volatile PasskeySim current;

  private final Application app;
  private final GpmPasskeys keys = new GpmPasskeys();
  private final Map<String, JSONArray> assetLinksFixtures = new HashMap<>();
  private volatile AssetLinks.Fetcher fetcher = AssetLinks.HTTP;

  private PasskeySim(Application app) {
    this.app = app;
  }

  /** Installs the provider for [app], once per JVM: a later call returns the same one. */
  public static synchronized PasskeySim install(Application app) {
    if (current == null) {
      current = new PasskeySim(app);
      current.configureFromLaunch();
      PlayServicesData.register(
          STORE,
          new PlayServicesData.Store() {
            @Override
            public JSONObject save(PlayServicesData.Move move) throws JSONException {
              // The account's: every move takes them, as a new phone signed in to it has them.
              return current.keys.save();
            }

            @Override
            public void load(JSONObject saved) throws JSONException {
              current.keys.load(saved);
            }
          });
    }
    Credentials.passkeys = current;
    return current;
  }

  /** For tests: a provider of its own, with no network. */
  static PasskeySim installForTest(Application app) {
    PasskeySim sim = new PasskeySim(app);
    sim.fetcher =
        url -> {
          throw new java.net.UnknownHostException("no network in a test: " + url);
        };
    Credentials.passkeys = sim;
    return sim;
  }

  static PasskeySim current() {
    return current;
  }

  private void configureFromLaunch() {
    String documents = System.getProperty(AssetLinks.DOCUMENTS_PROPERTY);
    if (documents != null && !documents.isEmpty()) {
      try {
        command(new JSONObject().put("assetLinks", new JSONObject(documents)));
      } catch (JSONException | RuntimeException e) {
        throw new IllegalArgumentException(AssetLinks.DOCUMENTS_PROPERTY + ": " + e.getMessage(), e);
      }
    }
    for (JSONObject entry : LaunchState.take("passkeys")) {
      try {
        command(entry);
      } catch (JSONException | RuntimeException e) {
        throw new IllegalArgumentException("state section 'passkeys': " + e.getMessage(), e);
      }
    }
  }

  void fetcher(AssetLinks.Fetcher fetcher) {
    this.fetcher = fetcher;
  }

  @Override
  public String account() {
    Credentials.GoogleAccounts accounts = Credentials.googleAccounts;
    return accounts == null ? null : accounts.account();
  }

  @Override
  public String verify(String pkg, String rpId) {
    JSONArray fixture;
    synchronized (this) {
      fixture = assetLinksFixtures.get(rpId);
    }
    try {
      JSONObject result =
          AssetLinks.check(
              AssetLinks.MODE_ENFORCE,
              rpId,
              pkg,
              AssetLinks.fingerprint(signingCertificate(pkg)),
              fixture,
              fetcher);
      if (result.optBoolean("ok", false)) return null;
      String why = result.optString("reason") + ": " + result.optString("detail");
      System.err.println("passkeys: asset links of " + rpId + " for " + pkg + ": " + why);
      return why;
    } catch (JSONException e) {
      return String.valueOf(e);
    }
  }

  @Override
  public boolean excluded(String requestJson) {
    return keys.excluded(requestJson, account());
  }

  @Override
  public String register(String pkg, String requestJson) throws Exception {
    return keys.register(pkg, origin(pkg), requestJson, account());
  }

  @Override
  public JSONArray candidates(String requestJson) throws JSONException {
    JSONArray out = new JSONArray();
    List<GpmPasskeys.Passkey> found = keys.candidates(requestJson, account());
    for (GpmPasskeys.Passkey key : found) out.put(key.describe());
    return out;
  }

  @Override
  public String assertion(String pkg, String credentialId, String requestJson) throws Exception {
    GpmPasskeys.Passkey key = keys.key(credentialId);
    String account = account();
    if (key == null || !key.account.equals(account == null ? "" : account)) {
      // Removed, or another account's: the device's account doesn't hold it.
      throw new IllegalStateException("no passkey " + credentialId + " in this account");
    }
    return GpmPasskeys.assertion(key, pkg, origin(pkg), requestJson);
  }

  /** The {@code passkeys} command. */
  public synchronized JSONObject command(JSONObject c) throws JSONException {
    JSONObject documents = c.optJSONObject("assetLinks");
    if (c.has("assetLinks") && documents == null) {
      throw new IllegalArgumentException("assetLinks maps each rp.id to its statement list");
    }
    if (documents != null) {
      for (Iterator<String> it = documents.keys(); it.hasNext(); ) {
        String rpId = it.next();
        Object statements = documents.get(rpId);
        if (statements == JSONObject.NULL) {
          assetLinksFixtures.remove(rpId);
        } else if (statements instanceof JSONArray) {
          assetLinksFixtures.put(rpId, (JSONArray) statements);
        } else {
          throw new IllegalArgumentException(
              "assetLinks." + rpId + " is a statement list (assetlinks.json's array), or null");
        }
      }
    }
    if (c.has("delete") && !keys.delete(c.getString("delete"))) {
      throw new IllegalArgumentException("no passkey " + c.getString("delete"));
    }
    if (c.optBoolean("clear", false)) keys.clear();
    return new JSONObject()
        .put("account", account() == null ? JSONObject.NULL : account())
        .put("passkeys", keys.describe())
        .put("assetLinks", new JSONArray(assetLinksFixtures.keySet()));
  }

  private String origin(String pkg) {
    try {
      return RestoreKeys.apkKeyHashOrigin(signingCertificate(pkg));
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private byte[] signingCertificate(String pkg) {
    try {
      if (app == null) return null;
      PackageInfo info =
          app.getPackageManager().getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
      Signature[] signatures = info.signatures;
      return signatures != null && signatures.length > 0 ? signatures[0].toByteArray() : null;
    } catch (Exception e) {
      return null;
    }
  }
}
