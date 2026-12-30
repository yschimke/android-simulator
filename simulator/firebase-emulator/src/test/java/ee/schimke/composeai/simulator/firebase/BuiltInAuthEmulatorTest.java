package ee.schimke.composeai.simulator.firebase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class BuiltInAuthEmulatorTest {
  private static final String PROJECT = "demo-app";
  private long now = 1_800_000_000_000L;
  private final BuiltInAuthEmulator emulator = new BuiltInAuthEmulator(() -> PROJECT, () -> now);
  private FirebaseEmulatorConfig.HostPort at;

  @Before
  public void start() throws Exception {
    at = emulator.start();
  }

  @After
  public void stop() {
    emulator.stop();
  }

  private static String base64(String text) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes());
  }

  private static JSONObject claims(String jwt) throws Exception {
    return new JSONObject(new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1])));
  }

  private static String googleToken(String sub, String email) throws Exception {
    JSONObject claims =
        new JSONObject()
            .put("iss", "https://accounts.google.com")
            .put("sub", sub)
            .put("email", email)
            .put("email_verified", true)
            .put("name", "Test User");
    return base64("{\"alg\":\"RS256\"}") + "." + base64(claims.toString()) + ".c2ln";
  }

  /** The reply; an error's is its {@code error} object. */
  private JSONObject post(String path, JSONObject body) throws Exception {
    HttpURLConnection connection =
        (HttpURLConnection) new URL(at.httpOrigin() + path).openConnection();
    connection.setRequestMethod("POST");
    connection.setDoOutput(true);
    connection.getOutputStream().write(body.toString().getBytes(StandardCharsets.UTF_8));
    boolean ok = connection.getResponseCode() == 200;
    try (InputStream in = ok ? connection.getInputStream() : connection.getErrorStream()) {
      JSONObject reply = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      return ok ? reply : reply.getJSONObject("error");
    }
  }

  private JSONObject accounts(String method, JSONObject body) throws Exception {
    return post("/identitytoolkit.googleapis.com/v1/accounts:" + method + "?key=any", body);
  }

  private JSONObject google(String token) throws Exception {
    return accounts(
        "signInWithIdp",
        new JSONObject()
            .put(
                "postBody",
                "id_token=" + URLEncoder.encode(token, "UTF-8") + "&providerId=google.com")
            .put("requestUri", "http://localhost")
            .put("returnSecureToken", true));
  }

  private JSONObject lookup(String idToken) throws Exception {
    return accounts("lookup", new JSONObject().put("idToken", idToken))
        .getJSONArray("users")
        .getJSONObject(0);
  }

  @Test
  public void signsInWithGoogleAsTheSameUserEachTime() throws Exception {
    JSONObject first = google(googleToken("g-1", "a@example.com"));
    assertTrue(first.getBoolean("isNewUser"));
    assertEquals("Test User", first.getString("displayName"));
    JSONObject claims = claims(first.getString("idToken"));
    assertEquals("https://securetoken.google.com/" + PROJECT, claims.getString("iss"));
    assertEquals(PROJECT, claims.getString("aud"));
    assertEquals(now / 1000 + 3600, claims.getLong("exp"));
    assertEquals(
        "google.com", claims.getJSONObject("firebase").getString("sign_in_provider"));

    JSONObject user = lookup(first.getString("idToken"));
    assertEquals("a@example.com", user.getString("email"));
    assertTrue(user.getBoolean("emailVerified"));
    assertEquals(
        "g-1", user.getJSONArray("providerUserInfo").getJSONObject(0).getString("rawId"));

    JSONObject again = google(googleToken("g-1", "a@example.com"));
    assertFalse(again.getBoolean("isNewUser"));
    assertEquals(first.getString("localId"), again.getString("localId"));
    assertNotEquals(
        first.getString("localId"),
        google(googleToken("g-2", "b@example.com")).getString("localId"));
    assertEquals(
        2, FirebaseEmulatorClient.listAuthUsers(at, PROJECT).getJSONArray("userInfo").length());
  }

  /** What FirebaseAuth on Android sends: the v3 API's names, and the account read back after. */
  @Test
  public void answersTheAndroidSdksOlderNames() throws Exception {
    String v3 = "/www.googleapis.com/identitytoolkit/v3/relyingparty/";
    JSONObject signedIn =
        post(
            v3 + "verifyAssertion?key=any",
            new JSONObject()
                .put(
                    "postBody",
                    "id_token=" + googleToken("g-1", "a@example.com") + "&providerId=google.com")
                .put("returnIdpCredential", true));
    JSONObject token = new JSONObject().put("idToken", signedIn.getString("idToken"));
    assertEquals(
        signedIn.getString("localId"),
        post(v3 + "getAccountInfo?key=any", token)
            .getJSONArray("users")
            .getJSONObject(0)
            .getString("localId"));
    assertEquals(0, post(v3 + "deleteAccount?key=any", token).length());
    JSONObject login = new JSONObject().put("email", "p@example.com").put("password", "secret1");
    String made = post(v3 + "signupNewUser?key=any", login).getString("localId");
    assertEquals(made, post(v3 + "verifyPassword?key=any", login).getString("localId"));
  }

  @Test
  public void refreshesATokenOnTheDevicesClock() throws Exception {
    JSONObject signedIn = google(googleToken("g-1", "a@example.com"));
    now += 7_200_000;
    JSONObject refreshed =
        post(
            "/securetoken.googleapis.com/v1/token?key=any",
            new JSONObject()
                .put("grant_type", "refresh_token")
                .put("refresh_token", signedIn.getString("refreshToken")));
    assertEquals(signedIn.getString("localId"), refreshed.getString("user_id"));
    JSONObject claims = claims(refreshed.getString("id_token"));
    assertEquals(now / 1000 + 3600, claims.getLong("exp"));
    assertEquals("google.com", claims.getJSONObject("firebase").getString("sign_in_provider"));

    JSONObject android =
        post(
            "/securetoken.googleapis.com/v1/token?key=any",
            new JSONObject()
                .put("grantType", "refresh_token")
                .put("refreshToken", signedIn.getString("refreshToken")));
    assertEquals(signedIn.getString("localId"), android.getString("user_id"));
  }

  @Test
  public void refreshesAnAccountWhoseIdHasDots() throws Exception {
    FirebaseEmulatorClient.createAuthUser(
        at, PROJECT, "p@example.com", "secret1", null, "test.user.1");
    JSONObject signedIn =
        accounts(
            "signInWithPassword",
            new JSONObject().put("email", "p@example.com").put("password", "secret1"));
    JSONObject refreshed =
        post(
            "/securetoken.googleapis.com/v1/token?key=any",
            new JSONObject().put("refreshToken", signedIn.getString("refreshToken")));
    assertEquals("test.user.1", refreshed.getString("user_id"));
  }

  @Test
  public void offRefusesNewSignInsAndKeepsTheOneSignedIn() throws Exception {
    JSONObject signedIn = google(googleToken("g-1", "a@example.com"));
    emulator.setEnabled(false);
    assertTrue(
        google(googleToken("g-1", "a@example.com"))
            .getString("message")
            .startsWith("INVALID_IDP_RESPONSE"));
    assertTrue(
        accounts("signUp", new JSONObject())
            .getString("message")
            .startsWith("OPERATION_NOT_ALLOWED"));
    assertEquals(
        signedIn.getString("localId"), lookup(signedIn.getString("idToken")).getString("localId"));
    emulator.setEnabled(true);
    assertFalse(google(googleToken("g-1", "a@example.com")).getBoolean("isNewUser"));
  }

  @Test
  public void signsInWithAPassword() throws Exception {
    JSONObject login = new JSONObject().put("email", "p@example.com").put("password", "secret1");
    JSONObject made = accounts("signUp", login);
    assertEquals("EMAIL_EXISTS", accounts("signUp", login).getString("message"));
    assertEquals(
        made.getString("localId"), accounts("signInWithPassword", login).getString("localId"));
    login.put("password", "wrong-one");
    assertEquals(
        "INVALID_LOGIN_CREDENTIALS", accounts("signInWithPassword", login).getString("message"));
  }

  @Test
  public void anAnonymousAccountIsKeptWhenGoogleIsLinkedToIt() throws Exception {
    JSONObject anonymous = accounts("signUp", new JSONObject().put("returnSecureToken", true));
    JSONObject linked =
        accounts(
            "signInWithIdp",
            new JSONObject()
                .put("idToken", anonymous.getString("idToken"))
                .put(
                    "postBody",
                    "id_token=" + googleToken("g-1", "a@example.com") + "&providerId=google.com"));
    assertEquals(anonymous.getString("localId"), linked.getString("localId"));
    assertEquals("a@example.com", lookup(linked.getString("idToken")).getString("email"));
  }

  @Test
  public void deletesAnAccount() throws Exception {
    String token = google(googleToken("g-1", "a@example.com")).getString("idToken");
    accounts("delete", new JSONObject().put("idToken", token));
    assertEquals(
        "USER_NOT_FOUND",
        accounts("lookup", new JSONObject().put("idToken", token)).getString("message"));
  }

  @Test
  public void whatItDoesNotSupportIsRefusedByName() throws Exception {
    String message = accounts("sendVerificationCode", new JSONObject()).getString("message");
    assertTrue(message, message.startsWith("OPERATION_NOT_ALLOWED"));
    assertTrue(message, message.contains("sendVerificationCode"));
  }

  @Test
  public void itsAccountsMoveToTheNextRun() throws Exception {
    JSONObject signedIn = google(googleToken("g-1", "a@example.com"));
    emulator.setEnabled(false);
    JSONObject saved = new JSONObject(emulator.save().toString());
    emulator.stop();

    BuiltInAuthEmulator next = new BuiltInAuthEmulator(() -> PROJECT, () -> now);
    next.load(saved);
    at = next.start();
    try {
      assertFalse(next.enabled());
      JSONObject user = lookup(signedIn.getString("idToken"));
      assertEquals("Test User", user.getString("displayName"));
      next.setEnabled(true);
      assertFalse(google(googleToken("g-1", "a@example.com")).getBoolean("isNewUser"));
    } finally {
      next.stop();
    }
  }

  @Test
  public void whoeverKeepsTheAccountsHearsOfEachBeforeTheAppDoes() throws Exception {
    JSONObject[] kept = new JSONObject[1];
    BuiltInAuthEmulator[] made = new BuiltInAuthEmulator[1];
    made[0] =
        new BuiltInAuthEmulator(
            () -> PROJECT,
            () -> now,
            () -> {
              try {
                kept[0] = made[0].save();
              } catch (org.json.JSONException e) {
                throw new AssertionError(e);
              }
            });
    at = made[0].start();
    try {
      google(googleToken("g-1", "a@example.com"));
      assertEquals(1, kept[0].getJSONArray("users").length());
      made[0].setEnabled(false);
      made[0].reset();
      assertTrue(made[0].enabled());
      assertEquals(0, made[0].save().getJSONArray("users").length());
    } finally {
      made[0].stop();
    }
  }

  @Test
  public void theSpecNamesItForAuthOnly() {
    FirebaseEmulatorConfig config =
        FirebaseEmulatorConfig.parseSpec("auth=builtin,firestore=8080", null);
    assertTrue(config.builtInAuth());
    assertFalse(config.isEmpty());
    assertEquals(null, config.service(FirebaseEmulatorConfig.Service.AUTH));
    assertTrue(FirebaseEmulatorConfig.fromJson(config.toJson()).builtInAuth());
    FirebaseEmulatorConfig off = FirebaseEmulatorConfig.parseSpec("auth=none", null);
    assertEquals(Boolean.FALSE, FirebaseEmulatorConfig.fromJson(off.toJson()).builtInAuth());
    FirebaseEmulatorConfig unsaid = FirebaseEmulatorConfig.parseSpec("firestore=8080", null);
    assertEquals(null, FirebaseEmulatorConfig.fromJson(unsaid.toJson()).builtInAuth());
    org.junit.Assert.assertThrows(
        IllegalArgumentException.class,
        () -> FirebaseEmulatorConfig.parseSpec("firestore=builtin", null));
  }
}
