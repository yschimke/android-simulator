package ee.schimke.composeai.simulator.firebase;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The part of the Firebase Authentication Emulator a sign-in needs, inside the simulator's own JVM:
 * no Firebase CLI, no Node and no network, so it runs in a simulator service's jail. {@code
 * FirebaseAuth.useEmulator} points the app at it, on a loopback port of its own.
 *
 * <p>It signs in with an identity provider's ID token (Google's, as the simulator mints them: the
 * signature is not checked, as the Firebase emulator does not check it), with an email and
 * password, and anonymously, and answers the account lookups, updates and token refreshes that
 * follow. Phone numbers, email links and codes, and multi-factor sign-in are refused with {@code
 * OPERATION_NOT_ALLOWED}: those need the real emulator ({@code --firebase-emulator auth}).
 *
 * <p>Firebase's SDK cannot be pointed back at the real service, so turning this off ({@link
 * #setEnabled}) leaves it answering, and refusing new sign-ins as Firebase itself refuses the
 * simulator's Google account. An account already signed in stays so.
 */
public final class BuiltInAuthEmulator {

  private static final String TOOLKIT = "/identitytoolkit.googleapis.com/";
  private static final long TOKEN_SECONDS = 3600;
  private static final String ID_CHARS =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

  /** A request refused as Firebase refuses it: [code] is what the SDK's exception is chosen by. */
  private static final class Refusal extends Exception {
    Refusal(String code) {
      super(code);
    }
  }

  private static final class User {
    final String localId;
    String email;
    boolean emailVerified;
    String displayName;
    String photoUrl;
    String passwordHash;
    long createdAt;
    long lastLoginAt;

    /** By provider id ({@code google.com}): its {@code providerUserInfo} entry. */
    final Map<String, JSONObject> providers = new LinkedHashMap<>();

    User(String localId) {
      this.localId = localId;
    }
  }

  private final Supplier<String> projectId;
  private final LongSupplier clock;
  private final SecureRandom random = new SecureRandom();

  /** By local id, in the order they were created. Guarded by this. */
  private final Map<String, User> users = new LinkedHashMap<>();

  /** Run after each request that may have changed the accounts, before its answer goes out. */
  private final Runnable changed;

  private HttpServer server;
  private volatile boolean enabled = true;

  /** [projectId] is the app's Firebase project, for its tokens; [clock] the device's time. */
  public BuiltInAuthEmulator(Supplier<String> projectId, LongSupplier clock) {
    this(projectId, clock, () -> {});
  }

  /** One whose accounts are to be kept elsewhere: [changed] runs before each answer, unlocked. */
  public BuiltInAuthEmulator(
      Supplier<String> projectId, LongSupplier clock, Runnable changed) {
    this.projectId = projectId;
    this.clock = clock;
    this.changed = changed;
  }

  /** Starts it on a free loopback port, once; where it listens. */
  public synchronized FirebaseEmulatorConfig.HostPort start() throws IOException {
    if (server == null) {
      HttpServer created =
          HttpServer.create(new InetSocketAddress(FirebaseEmulatorConfig.DEFAULT_HOST, 0), 0);
      created.createContext("/", this::handle);
      // The server's thread is a daemon if the one that starts it is: it must not keep the
      // simulator's JVM alive.
      Thread starter = new Thread(created::start, "firebase-auth-emulator");
      starter.setDaemon(true);
      starter.start();
      try {
        starter.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      server = created;
    }
    return new FirebaseEmulatorConfig.HostPort(
        FirebaseEmulatorConfig.DEFAULT_HOST, server.getAddress().getPort());
  }

  public synchronized void stop() {
    if (server != null) server.stop(0);
    server = null;
  }

  /** Whether new sign-ins are let in. */
  public boolean enabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  // ---- HTTP ----

  private void handle(HttpExchange exchange) throws IOException {
    int status = 200;
    JSONObject reply;
    try {
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      reply = answer(exchange, body);
      changed.run();
    } catch (Refusal e) {
      status = 400;
      reply = error(400, e.getMessage());
    } catch (JSONException | RuntimeException e) {
      status = 400;
      reply = error(400, "INVALID_ARGUMENT : " + e.getMessage());
    }
    byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private synchronized JSONObject answer(HttpExchange exchange, String body)
      throws JSONException, Refusal {
    String path = exchange.getRequestURI().getPath();
    if (path.startsWith("/emulator/v1/projects/") && path.endsWith("/accounts")) {
      users.clear();
      return new JSONObject();
    }
    if (path.endsWith("/token") && path.contains("securetoken.googleapis.com")) {
      return refresh(body);
    }
    JSONObject request = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
    if (path.startsWith(TOOLKIT) && path.contains("/projects/")) {
      if (path.endsWith("/accounts:query")) return query();
      if (path.endsWith("/accounts")) return create(request);
    }
    // The SDK asks how reCAPTCHA is enforced before an email sign-in: not at all.
    if (path.endsWith("/recaptchaConfig")) {
      return new JSONObject().put("recaptchaEnforcementState", new JSONArray());
    }
    // Each by its v1 name, then the v3 one (.../v3/relyingparty/) the Android SDK still calls.
    switch (path.substring(path.lastIndexOf('/') + 1)) {
      case "accounts:signInWithIdp":
      case "verifyAssertion":
        return signInWithIdp(request);
      case "accounts:signUp":
      case "signupNewUser":
        return signUp(request);
      case "accounts:signInWithPassword":
      case "verifyPassword":
        return signInWithPassword(request);
      case "accounts:lookup":
      case "getAccountInfo":
        return new JSONObject()
            .put("users", new JSONArray().put(describe(userOf(request.optString("idToken")))));
      case "accounts:update":
      case "setAccountInfo":
        return update(request);
      case "accounts:delete":
      case "deleteAccount":
        users.remove(userOf(request.optString("idToken")).localId);
        return new JSONObject();
      case "accounts:createAuthUri":
      case "createAuthUri":
        return createAuthUri(request);
      default:
        throw new Refusal(
            "OPERATION_NOT_ALLOWED : the simulator's built-in Auth emulator does not support "
                + path);
    }
  }

  private static JSONObject error(int code, String message) {
    try {
      JSONObject detail =
          new JSONObject()
              .put("message", message)
              .put("reason", "invalid")
              .put("domain", "global");
      return new JSONObject()
          .put(
              "error",
              new JSONObject()
                  .put("code", code)
                  .put("message", message)
                  .put("errors", new JSONArray().put(detail)));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---- Signing in ----

  private JSONObject signInWithIdp(JSONObject request) throws JSONException, Refusal {
    Map<String, String> post = form(request.optString("postBody"));
    String provider = post.get("providerId");
    String idToken = post.get("id_token");
    if (provider == null) throw new Refusal("INVALID_CREDENTIAL_OR_PROVIDER_ID");
    if (!enabled) {
      throw new Refusal(
          "INVALID_IDP_RESPONSE : the simulator's Auth emulator is off, and Firebase does not"
              + " accept its unsigned ID token");
    }
    if (idToken == null) {
      throw new Refusal(
          "OPERATION_NOT_ALLOWED : the simulator's built-in Auth emulator needs an ID token");
    }
    JSONObject claims = claims(idToken);
    String rawId = claims == null ? "" : claims.optString("sub");
    if (rawId.isEmpty()) throw new Refusal("INVALID_IDP_RESPONSE : not an ID token");
    String email = text(claims, "email");

    User linked = null;
    User byEmail = null;
    for (User user : users.values()) {
      JSONObject info = user.providers.get(provider);
      if (info != null && rawId.equals(info.optString("rawId"))) linked = user;
      if (email != null && email.equalsIgnoreCase(user.email)) byEmail = user;
    }
    User user;
    boolean isNew = false;
    if (text(request, "idToken") != null) {
      // Adds the provider to the account already signed in (linkWithCredential).
      user = userOf(request.optString("idToken"));
      if (linked != null && linked != user) throw new Refusal("FEDERATED_USER_ID_ALREADY_LINKED");
    } else if (linked != null) {
      user = linked;
    } else if (byEmail != null) {
      user = byEmail;
    } else {
      user = newUser(null);
      isNew = true;
    }
    JSONObject info =
        new JSONObject()
            .put("providerId", provider)
            .put("rawId", rawId)
            .put("federatedId", rawId)
            .putOpt("email", email)
            .putOpt("displayName", text(claims, "name"))
            .putOpt("photoUrl", text(claims, "picture"));
    user.providers.put(provider, info);
    if (user.email == null) user.email = email;
    if (email != null && email.equalsIgnoreCase(user.email)) {
      user.emailVerified |= claims.optBoolean("email_verified");
    }
    if (user.displayName == null) user.displayName = text(claims, "name");
    if (user.photoUrl == null) user.photoUrl = text(claims, "picture");
    return signedIn(user, provider)
        .put("providerId", provider)
        .put(
            "federatedId",
            "google.com".equals(provider) ? "https://accounts.google.com/" + rawId : rawId)
        .put("emailVerified", user.emailVerified)
        .putOpt("fullName", text(claims, "name"))
        .putOpt("firstName", text(claims, "given_name"))
        .putOpt("lastName", text(claims, "family_name"))
        .putOpt("photoUrl", user.photoUrl)
        .put("oauthIdToken", idToken)
        .put("rawUserInfo", claims.toString())
        .put("isNewUser", isNew);
  }

  private JSONObject signUp(JSONObject request) throws JSONException, Refusal {
    String email = text(request, "email");
    String password = text(request, "password");
    if (text(request, "idToken") != null) return update(request);
    requireEnabled();
    if (email == null) return signedIn(newUser(null), "anonymous");
    checkNewEmail(email, null);
    checkPassword(password);
    User user = newUser(null);
    setPassword(user, email, password);
    user.displayName = text(request, "displayName");
    return signedIn(user, "password");
  }

  private JSONObject signInWithPassword(JSONObject request) throws JSONException, Refusal {
    requireEnabled();
    User user = byEmail(text(request, "email"));
    String password = text(request, "password");
    if (user == null
        || user.passwordHash == null
        || password == null
        || !user.passwordHash.equals(hash(user.localId, password))) {
      throw new Refusal("INVALID_LOGIN_CREDENTIALS");
    }
    return signedIn(user, "password").put("registered", true);
  }

  private JSONObject createAuthUri(JSONObject request) throws JSONException {
    User user = byEmail(text(request, "identifier"));
    JSONArray methods = new JSONArray();
    if (user != null) user.providers.keySet().forEach(methods::put);
    return new JSONObject().put("registered", user != null).put("signinMethods", methods);
  }

  private JSONObject update(JSONObject request) throws JSONException, Refusal {
    User user = userOf(request.optString("idToken"));
    String email = text(request, "email");
    String password = text(request, "password");
    if (email != null) checkNewEmail(email, user);
    if (password != null) checkPassword(password);
    if (password != null) {
      setPassword(user, email != null ? email : user.email, password);
    } else if (email != null) {
      user.email = email;
      user.emailVerified = false;
    }
    if (request.has("displayName")) user.displayName = text(request, "displayName");
    if (request.has("photoUrl")) user.photoUrl = text(request, "photoUrl");
    JSONArray cleared = request.optJSONArray("deleteAttribute");
    for (int i = 0; cleared != null && i < cleared.length(); i++) {
      if ("DISPLAY_NAME".equals(cleared.optString(i))) user.displayName = null;
      if ("PHOTO_URL".equals(cleared.optString(i))) user.photoUrl = null;
    }
    JSONArray unlinked = request.optJSONArray("deleteProvider");
    for (int i = 0; unlinked != null && i < unlinked.length(); i++) {
      user.providers.remove(unlinked.optString(i));
      if ("password".equals(unlinked.optString(i))) user.passwordHash = null;
    }
    JSONObject out = signedIn(user, provider(user));
    JSONObject described = describe(user);
    return out.put("providerUserInfo", described.get("providerUserInfo"))
        .put("emailVerified", user.emailVerified)
        .putOpt("photoUrl", user.photoUrl);
  }

  private JSONObject refresh(String body) throws JSONException, Refusal {
    String token;
    if (body.trim().startsWith("{")) {
      JSONObject request = new JSONObject(body);
      // The Android SDK sends the API's camel-case name, the REST documentation the other.
      token = text(request, "refreshToken");
      if (token == null) token = text(request, "refresh_token");
    } else {
      token = form(body).get("refresh_token");
    }
    // The last dot: an account made with an id of its own can have one in it.
    int dot = token == null ? -1 : token.lastIndexOf('.');
    User user = dot > 0 ? users.get(token.substring(0, dot)) : null;
    if (user == null) throw new Refusal("INVALID_REFRESH_TOKEN");
    String provider =
        new String(Base64.getUrlDecoder().decode(token.substring(dot + 1)), StandardCharsets.UTF_8);
    String idToken = mint(user, provider);
    return new JSONObject()
        .put("id_token", idToken)
        .put("access_token", idToken)
        .put("refresh_token", token)
        .put("expires_in", String.valueOf(TOKEN_SECONDS))
        .put("token_type", "Bearer")
        .put("user_id", user.localId)
        .put("project_id", projectId.get());
  }

  // ---- The `firebase` command's admin calls ----

  private JSONObject create(JSONObject request) throws JSONException, Refusal {
    String id = text(request, "localId");
    if (id != null && users.containsKey(id)) throw new Refusal("DUPLICATE_LOCAL_ID");
    String email = text(request, "email");
    String password = text(request, "password");
    if (email != null) checkNewEmail(email, null);
    if (password != null) {
      if (email == null) throw new Refusal("MISSING_EMAIL");
      checkPassword(password);
    }
    User user = newUser(id);
    user.email = email;
    user.displayName = text(request, "displayName");
    if (password != null) setPassword(user, email, password);
    return describe(user);
  }

  private JSONObject query() throws JSONException {
    JSONArray all = new JSONArray();
    for (User user : users.values()) all.put(describe(user));
    return new JSONObject().put("recordsCount", String.valueOf(users.size())).put("userInfo", all);
  }

  // ---- Accounts ----

  private void requireEnabled() throws Refusal {
    if (!enabled) throw new Refusal("OPERATION_NOT_ALLOWED : the simulator's Auth emulator is off");
  }

  private User newUser(String id) {
    String localId = id;
    if (localId == null) {
      StringBuilder made = new StringBuilder();
      for (int i = 0; i < 28; i++) made.append(ID_CHARS.charAt(random.nextInt(ID_CHARS.length())));
      localId = made.toString();
    }
    User user = new User(localId);
    user.createdAt = clock.getAsLong();
    user.lastLoginAt = user.createdAt;
    users.put(localId, user);
    return user;
  }

  private User byEmail(String email) {
    if (email == null) return null;
    for (User user : users.values()) if (email.equalsIgnoreCase(user.email)) return user;
    return null;
  }

  /** The account [idToken], one of this emulator's, was issued to. */
  private User userOf(String idToken) throws Refusal {
    JSONObject claims = claims(idToken);
    if (claims == null) throw new Refusal("INVALID_ID_TOKEN");
    User user = users.get(claims.optString("user_id"));
    if (user == null) throw new Refusal("USER_NOT_FOUND");
    return user;
  }

  private void checkNewEmail(String email, User owner) throws Refusal {
    User taken = byEmail(email);
    if (taken != null && taken != owner) throw new Refusal("EMAIL_EXISTS");
    if (email.indexOf('@') <= 0) throw new Refusal("INVALID_EMAIL");
  }

  private static void checkPassword(String password) throws Refusal {
    if (password == null) throw new Refusal("MISSING_PASSWORD");
    if (password.length() < 6) {
      throw new Refusal("WEAK_PASSWORD : Password should be at least 6 characters");
    }
  }

  private static void setPassword(User user, String email, String password)
      throws JSONException, Refusal {
    if (email == null) throw new Refusal("MISSING_EMAIL");
    user.email = email;
    user.passwordHash = hash(user.localId, password);
    user.providers.put(
        "password",
        new JSONObject()
            .put("providerId", "password")
            .put("rawId", email)
            .put("federatedId", email)
            .put("email", email));
  }

  private static String provider(User user) {
    return user.providers.isEmpty() ? "anonymous" : user.providers.keySet().iterator().next();
  }

  private JSONObject describe(User user) throws JSONException {
    JSONArray providers = new JSONArray();
    user.providers.values().forEach(providers::put);
    return new JSONObject()
        .put("localId", user.localId)
        .putOpt("email", user.email)
        .put("emailVerified", user.emailVerified)
        .putOpt("displayName", user.displayName)
        .putOpt("photoUrl", user.photoUrl)
        .putOpt("passwordHash", user.passwordHash)
        .put("providerUserInfo", providers)
        .put("validSince", String.valueOf(user.createdAt / 1000))
        .put("createdAt", String.valueOf(user.createdAt))
        .put("lastLoginAt", String.valueOf(user.lastLoginAt));
  }

  private JSONObject signedIn(User user, String provider) throws JSONException {
    user.lastLoginAt = clock.getAsLong();
    return new JSONObject()
        .put("localId", user.localId)
        .putOpt("email", user.email)
        .putOpt("displayName", user.displayName)
        .put("idToken", mint(user, provider))
        // The account and how it signed in: all a refresh needs.
        .put("refreshToken", user.localId + "." + base64(provider))
        .put("expiresIn", String.valueOf(TOKEN_SECONDS));
  }

  // ---- Tokens ----

  /** An ID token as the Firebase emulator's: a JWT nobody signed. */
  private String mint(User user, String provider) throws JSONException {
    long now = clock.getAsLong() / 1000;
    JSONObject identities = new JSONObject();
    for (Map.Entry<String, JSONObject> entry : user.providers.entrySet()) {
      if ("password".equals(entry.getKey())) continue;
      identities.put(entry.getKey(), new JSONArray().put(entry.getValue().optString("rawId")));
    }
    if (user.email != null) identities.put("email", new JSONArray().put(user.email));
    JSONObject claims =
        new JSONObject()
            .put("iss", "https://securetoken.google.com/" + projectId.get())
            .put("aud", projectId.get())
            .put("auth_time", user.lastLoginAt / 1000)
            .put("user_id", user.localId)
            .put("sub", user.localId)
            .put("iat", now)
            .put("exp", now + TOKEN_SECONDS)
            .putOpt("name", user.displayName)
            .putOpt("picture", user.photoUrl)
            .putOpt("email", user.email)
            .put("email_verified", user.emailVerified)
            .put(
                "firebase",
                new JSONObject().put("identities", identities).put("sign_in_provider", provider));
    if ("anonymous".equals(provider)) claims.put("provider_id", "anonymous");
    return base64(new JSONObject().put("alg", "none").put("typ", "JWT").toString())
        + "."
        + base64(claims.toString())
        + ".";
  }

  /** A JWT's claims, its signature not looked at; null for anything else. */
  private static JSONObject claims(String jwt) {
    String[] parts = jwt == null ? new String[0] : jwt.split("\\.");
    if (parts.length < 2) return null;
    try {
      return new JSONObject(
          new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
    } catch (JSONException | IllegalArgumentException e) {
      return null;
    }
  }

  private static String base64(String text) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  /** Not for safekeeping, only so a test's password is not written out in {@link #save}. */
  private static String hash(String salt, String password) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest((salt + ":" + password).getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Map<String, String> form(String body) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String pair : body.split("&")) {
      int eq = pair.indexOf('=');
      if (eq <= 0) continue;
      out.put(
          URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
          URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
    }
    return out;
  }

  private static String text(JSONObject from, String key) {
    if (from == null || from.isNull(key)) return null;
    String value = from.optString(key);
    return value.isEmpty() ? null : value;
  }

  // ---- Moving with the simulator ----

  /**
   * Its accounts and whether it is on: Firebase keeps an account whatever phone the app is on, so
   * the app still signed in after a restart or a restore finds its own.
   */
  public synchronized JSONObject save() throws JSONException {
    JSONArray all = new JSONArray();
    for (User user : users.values()) all.put(describe(user));
    return new JSONObject().put("enabled", enabled).put("users", all);
  }

  /** Without accounts, and on, as a new one. */
  public synchronized void reset() {
    enabled = true;
    users.clear();
  }

  public synchronized void load(JSONObject saved) throws JSONException {
    enabled = saved.optBoolean("enabled", true);
    users.clear();
    JSONArray all = saved.optJSONArray("users");
    for (int n = 0; all != null && n < all.length(); n++) {
      JSONObject entry = all.getJSONObject(n);
      User user = new User(entry.getString("localId"));
      user.email = text(entry, "email");
      user.emailVerified = entry.optBoolean("emailVerified");
      user.displayName = text(entry, "displayName");
      user.photoUrl = text(entry, "photoUrl");
      user.passwordHash = text(entry, "passwordHash");
      user.createdAt = Long.parseLong(entry.optString("createdAt", "0"));
      user.lastLoginAt = Long.parseLong(entry.optString("lastLoginAt", "0"));
      JSONArray providers = entry.optJSONArray("providerUserInfo");
      for (int i = 0; providers != null && i < providers.length(); i++) {
        JSONObject info = providers.getJSONObject(i);
        user.providers.put(info.getString("providerId"), info);
      }
      users.put(user.localId, user);
    }
  }
}
