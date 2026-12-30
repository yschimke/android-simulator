package ee.schimke.composeai.simulator.inspect;

import android.util.Log;
import ee.schimke.composeai.simulator.errors.ErrorReport;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Says in logcat when an app's server refused the simulator's own sign-in. The simulated Google
 * account's ID token and the Firebase Auth emulator's are signed by nobody, so a server that
 * verifies them answers 401 or 403, however signed in the app looks. An app that turns that into
 * "Something went wrong" (Confetti's "Error while adding bookmark") leaves nothing to go on.
 *
 * <p>Said whether or not the network inspector records, for OkHttp 5 as the inspector hooks it, by
 * {@link OkHttpSignInWatch}. Never the token itself.
 */
final class RefusedSignIn {

  static final String TAG = "SimulatorSignIn";

  /** The longest of the server's own words quoted. */
  static final int MAX_REASON = 300;

  /** Where the lines go: logcat, but for tests. */
  static volatile Consumer<String> log = message -> Log.w(TAG, message);

  /** The signatures on Google's simulated ID tokens: GmsAuth's own, and GoogleIdTokens'. */
  private static final Set<String> GOOGLE_SIGNATURES =
      Set.of(
          "sim-sig",
          Base64.getUrlEncoder()
              .withoutPadding()
              .encodeToString("simulator-signature".getBytes(StandardCharsets.UTF_8)));

  private RefusedSignIn() {}

  /** Whether a server's answer of [code] refuses who is asking. */
  static boolean refuses(int code) {
    return code == 401 || code == 403;
  }

  /** Whether [authorization], a request header's value, is a token the simulator made. */
  static boolean simulated(String authorization) {
    if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return false;
    }
    String token = authorization.substring(7).trim();
    // GmsAuth.DEFAULT_ACCESS_TOKEN.
    if (token.equals("ya29.simulator-access-token")) return true;
    String[] parts = token.split("\\.", -1);
    if (parts.length != 3) return false;
    if (GOOGLE_SIGNATURES.contains(parts[2])) return true;
    // The Firebase Auth emulator's, the simulator's own or Google's.
    if (!parts[2].isEmpty()) return false;
    try {
      String header = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
      return "none".equalsIgnoreCase(new JSONObject(header).optString("alg"));
    } catch (IllegalArgumentException | JSONException e) {
      return false;
    }
  }

  static void report(String method, String url, int code, String body) {
    String message = message(method, url, code, body);
    log.accept(message);
    ErrorReport.simulator("sign-in", message);
  }

  /** The line for a refusal, with the server's [body] when it has text. The URL has no query. */
  static String message(String method, String url, int code, String body) {
    String reason = body == null ? "" : body.strip().replaceAll("\\s+", " ");
    if (reason.length() > MAX_REASON) reason = reason.substring(0, MAX_REASON) + "…";
    return method
        + " "
        + withoutQuery(url)
        + " answered "
        + code
        + " to the simulated sign-in, whose token nobody signed: a server that verifies it refuses"
        + " it, so signed-in requests fail here"
        + (reason.isEmpty() ? "" : ". It said: " + reason);
  }

  private static String withoutQuery(String url) {
    try {
      URI uri = URI.create(url);
      return uri.getScheme() + "://" + uri.getRawAuthority() + uri.getRawPath();
    } catch (IllegalArgumentException e) {
      int query = url.indexOf('?');
      return query < 0 ? url : url.substring(0, query);
    }
  }
}
