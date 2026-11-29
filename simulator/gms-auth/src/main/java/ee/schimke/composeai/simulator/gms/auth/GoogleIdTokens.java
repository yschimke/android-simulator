package ee.schimke.composeai.simulator.gms.auth;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Google ID tokens as Sign in with Google returns them: a JWT whose claims an app or its server
 * reads ({@code iss}, {@code aud} the server client id, {@code sub}, {@code email}, {@code nonce}).
 * The signature is not Google's, so a server that verifies it against Google's keys rejects it;
 * one under test can skip the check, or the token can be set with {@code auth} {@code idToken}.
 */
final class GoogleIdTokens {

  private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

  static String mint(
      String subject,
      String email,
      String name,
      String givenName,
      String familyName,
      String audience,
      String nonce,
      String packageName) {
    long now = System.currentTimeMillis() / 1000L;
    try {
      JSONObject header = new JSONObject().put("alg", "RS256").put("kid", "simulator").put("typ", "JWT");
      JSONObject claims =
          new JSONObject()
              .put("iss", "https://accounts.google.com")
              .put("azp", packageName != null ? packageName : "simulator")
              .put("aud", audience != null ? audience : "simulator.apps.googleusercontent.com")
              .put("sub", subject)
              .put("email", email)
              .put("email_verified", true)
              .put("name", name)
              .put("given_name", givenName)
              .put("family_name", familyName)
              .put("iat", now)
              .put("exp", now + 3600);
      if (nonce != null) claims.put("nonce", nonce);
      return encode(header) + "." + encode(claims) + "." + B64URL.encodeToString(
          "simulator-signature".getBytes(StandardCharsets.UTF_8));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String encode(JSONObject json) {
    return B64URL.encodeToString(json.toString().getBytes(StandardCharsets.UTF_8));
  }

  private GoogleIdTokens() {}
}
