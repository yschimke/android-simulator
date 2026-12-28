package ee.schimke.composeai.simulator.apksim.play.signin;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.*;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Parcel;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Google accounts of the simulated device ({@code -Dapksim.google.accounts}, one by default), the tokens an app
 * gets for one, and what Play services keeps for the app: the accounts that have signed in to it, and saved passwords.
 */
final class GoogleAccounts {
  private static final String DEFAULT = "test.user@example.com";
  private static final String STORE = "apksim.google";
  private static final String AUTHORIZED = "authorized";
  private static final String SIGNED_OUT = "signedOut";
  private static final String PASSWORD = "password:";

  /** Of one the app is offered: a Google account, or the user name of a saved password or a passkey. */
  record Account(String email, String password, Passkeys.Key passkey) {
    Account(String email, String password) {
      this(email, password, null);
    }

    boolean google() {
      return password == null && passkey == null;
    }

    /** "ada.lovelace@..." is Ada Lovelace. */
    String name() {
      StringBuilder out = new StringBuilder();
      for (String part : email.replaceFirst("@.*", "").split("[._+-]+")) {
        if (part.isEmpty()) continue;
        out.append(out.length() == 0 ? "" : " ").append(part.substring(0, 1).toUpperCase(Locale.ROOT)).append(part.substring(1));
      }
      return out.toString();
    }

    String givenName() {
      return name().split(" ")[0];
    }

    String familyName() {
      int space = name().indexOf(' ');
      return space < 0 ? null : name().substring(space + 1);
    }

    /** The account's number, the same in every app: 21 digits. */
    String id() {
      return "1" + new BigInteger(1, sha(email)).mod(BigInteger.TEN.pow(20)).add(BigInteger.TEN.pow(20)).toString().substring(1);
    }
  }

  private GoogleAccounts() {}

  private static volatile String changed;  // by the `google accounts` command

  static void reset() {
    changed = null;
  }

  static void change(String accounts) {
    changed = accounts;
  }

  static List<Account> onDevice() {
    String now = changed;
    String given = now != null ? now : System.getProperty("apksim.google.accounts", DEFAULT).trim();
    List<Account> out = new ArrayList<>();
    if (given.equals("none")) return out;
    for (String email : given.split("[,\\s]+")) {
      if (!email.isEmpty()) out.add(new Account(email, null));
    }
    return out;
  }

  static SharedPreferences store(Application app) {
    return app.getSharedPreferences(STORE, 0);
  }

  /** Those of the device that have signed in to the app before, the last one first. */
  static List<Account> authorized(Application app) {
    List<String> known = List.of(store(app).getString(AUTHORIZED, "").split(" "));
    return onDevice().stream().filter(a -> known.contains(a.email()))
        .sorted(Comparator.comparingInt(a -> known.indexOf(a.email()))).toList();
  }

  /** The one signed in to the app, null after a sign-out or once the device no longer has it. */
  static Account current(Application app) {
    if (store(app).getBoolean(SIGNED_OUT, false)) return null;
    String last = store(app).getString(AUTHORIZED, "").split(" ")[0];
    return onDevice().stream().filter(a -> a.email().equals(last)).findFirst().orElse(null);
  }

  static void authorize(Application app, Account account) {
    StringBuilder known = new StringBuilder(account.email());
    for (Account a : authorized(app)) if (!a.equals(account)) known.append(' ').append(a.email());
    store(app).edit().putString(AUTHORIZED, known.toString()).remove(SIGNED_OUT).apply();
  }

  static void signOut(Application app) {
    store(app).edit().putBoolean(SIGNED_OUT, true).apply();
  }

  /** The app's access is taken back: the next sign-in is the first one again. */
  static void revoke(Application app) {
    store(app).edit().remove(AUTHORIZED).remove(SIGNED_OUT).apply();
  }

  static List<Account> passwords(Application app) {
    List<Account> out = new ArrayList<>();
    store(app).getAll().forEach((key, value) -> {
      if (key.startsWith(PASSWORD)) out.add(new Account(key.substring(PASSWORD.length()), String.valueOf(value)));
    });
    return out;
  }

  static void savePassword(Application app, String user, String password) {
    store(app).edit().putString(PASSWORD + user, password).apply();
  }

  static void forgetPasswords(Application app) {
    SharedPreferences.Editor edit = store(app).edit();
    for (Account a : passwords(app)) edit.remove(PASSWORD + a.email());
    edit.apply();
  }

  /** An ID token with the claims Google's has, for {@code audience}. Nobody can verify it: its signature is noise. */
  static String idToken(Account account, String audience, String nonce) {
    long now = System.currentTimeMillis() / 1000;
    try {
      JSONObject header = new JSONObject().put("alg", "RS256").put("kid", "apksim").put("typ", "JWT");
      JSONObject claims = new JSONObject()
          .put("iss", "https://accounts.google.com").put("azp", audience).put("aud", audience).put("sub", account.id())
          .put("email", account.email()).put("email_verified", true).put("name", account.name())
          .put("given_name", account.givenName()).put("family_name", account.familyName())
          .put("nonce", nonce).put("iat", now).put("exp", now + 3600);
      return base64(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
          + base64(claims.toString().getBytes(StandardCharsets.UTF_8)) + "." + noise(256);
    } catch (JSONException e) {
      throw new AssertionError(e);
    }
  }

  static String accessToken() {
    return "ya29.apksim-" + noise(60);
  }

  static String authorizationCode() {
    return "4/0apksim-" + noise(40);
  }

  /** A GoogleSignInAccount, with what {@code scopes} let the app see. */
  static void writeSignInAccount(Parcel p, Account account, List<String> scopes, String idToken, String code) {
    boolean profile = scopes.contains("profile") || scopes.contains("https://www.googleapis.com/auth/userinfo.profile");
    boolean email = scopes.contains("email") || scopes.contains("https://www.googleapis.com/auth/userinfo.email");
    int o = beginSafeParcel(p);
    writeIntField(p, 1, 3);
    writeStringField(p, 2, account.id());
    writeStringField(p, 3, idToken);
    if (email) writeStringField(p, 4, account.email());
    if (profile) writeStringField(p, 5, account.name());
    writeStringField(p, 7, code);
    writeLongField(p, 8, System.currentTimeMillis() / 1000 + 3600);
    writeStringField(p, 9, account.id());
    writeListField(p, 10, scopes, (out, scope) -> {
      int s = beginSafeParcel(out);
      writeIntField(out, 1, 1);
      writeStringField(out, 2, scope);
      finishSafeParcel(out, s);
    });
    if (profile) writeStringField(p, 11, account.givenName());
    if (profile) writeStringField(p, 12, account.familyName());
    finishSafeParcel(p, o);
  }

  private static String noise(int bytes) {
    byte[] out = new byte[bytes];
    new SecureRandom().nextBytes(out);
    return base64(out);
  }

  private static String base64(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static byte[] sha(String text) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }
}
