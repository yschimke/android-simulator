package ee.schimke.composeai.simulator.gms.auth;

import ee.schimke.composeai.simulator.PlayServicesData;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Google Play services Auth & Identity ({@code Identity} One Tap /
 * Authorization / Credential Saving, {@code GoogleSignIn}, {@code SmsRetriever}, and {@code Fido}).
 */
public final class GmsAuth {

  public static final String ACTION_SMS_RETRIEVED =
      "com.google.android.gms.auth.api.phone.SMS_RETRIEVED";
  public static final String EXTRA_SMS_MESSAGE =
      "com.google.android.gms.auth.api.phone.EXTRA_SMS_MESSAGE";
  public static final String EXTRA_STATUS = "com.google.android.gms.auth.api.phone.EXTRA_STATUS";
  public static final String ACTION_SIGN_IN_RESULT =
      "ee.schimke.composeai.simulator.gms.auth.SIGN_IN_RESULT";
  public static final String ACTION_CREDENTIAL_SAVE_RESULT =
      "ee.schimke.composeai.simulator.gms.auth.CREDENTIAL_SAVE_RESULT";

  /** The legacy {@code GoogleSignInClient}'s account picker, in place of Play services'. */
  public static final String ACTION_GOOGLE_SIGN_IN =
      "ee.schimke.composeai.simulator.gms.auth.GOOGLE_SIGN_IN";

  /** The picker's outcome on its result intent: 0, or the status the app's task fails with. */
  public static final String EXTRA_SIGN_IN_STATUS =
      "ee.schimke.composeai.simulator.gms.auth.SIGN_IN_STATUS";

  public static final int STATUS_SIGN_IN_REQUIRED = 4;
  public static final int STATUS_INTERNAL_ERROR = 8;
  public static final int STATUS_CANCELED = 16;

  /** {@code GoogleSignInStatusCodes.SIGN_IN_CANCELLED}: the person backed out of the picker. */
  public static final int STATUS_SIGN_IN_CANCELLED = 12501;

  /**
   * Where Play services keeps an app's legacy {@code GoogleSignIn} account: the app's own shared
   * preferences, so the app's backup rules decide whether a restore brings it back.
   */
  static final String SIGN_IN_PREFS = "com.google.android.gms.signin";

  static final String PREF_DEFAULT_ACCOUNT = "defaultGoogleSignInAccount";
  static final String PREF_ACCOUNT_PREFIX = "googleSignInAccount:";

  private static volatile GmsAuth active;

  private final Context context;
  private final Executor main;

  /**
   * What the simulator signs in as when nothing says otherwise. These are defaults, not
   * behaviour: a state file's {@code auth} section, the {@code auth} command and {@link
   * #configure} replace any of them, and {@link #reset} returns to them plus the state file.
   */
  public static final String DEFAULT_USER_ID = "sim-google-user-1";

  public static final String DEFAULT_EMAIL = "simulator@example.com";
  public static final String DEFAULT_DISPLAY_NAME = "Simulator User";
  public static final String DEFAULT_GIVEN_NAME = "Simulator";
  public static final String DEFAULT_FAMILY_NAME = "User";
  public static final String DEFAULT_ACCESS_TOKEN = "ya29.simulator-access-token";
  public static final String DEFAULT_SERVER_AUTH_CODE = "4/0simulator-auth-code";
  private static final List<String> DEFAULT_SCOPES = List.of("openid", "email", "profile");

  private volatile boolean signedIn;
  private volatile String userId;
  private volatile String email;
  private volatile String displayName;
  private volatile String givenName;
  private volatile String familyName;
  /** Null until configured: the token is then built from the account's claims. */
  private volatile String idToken;

  private volatile String accessToken;
  private volatile String serverAuthCode;
  private volatile List<String> scopes;
  private volatile int errorCode;
  private volatile boolean fidoAvailable;
  private volatile boolean smsRetrieverActive;
  private volatile String lastSmsMessage;

  /** The account has signed in to this app with Google before: {@code filterByAuthorizedAccounts}. */
  private volatile boolean authorized;

  /** Without an app context (unit tests), the app's sign-in: the account id it signed in as. */
  private volatile String appAccountMemory;

  /** The picker's policy: {@code auto}, {@code ask} or {@code cancel}. */
  private volatile String pickerPolicy;

  /** Picker requests waiting for an {@code auth} {@code answer} under {@code ask}. */
  private final List<PickerRequest> waiting = new java.util.ArrayList<>();

  private int nextRequestId = 1;
  private PickerSink pickerSink;

  /** The {@code auth} entries of the launch state; {@link #reset} applies them again. */
  private final List<JSONObject> baseline = new java.util.ArrayList<>();

  GmsAuth(Context context, Executor main) {
    this.context = context;
    this.main = main;
    resetToDefaults();
    baseline.addAll(ee.schimke.composeai.simulator.LaunchState.take("auth"));
    applyBaseline();
  }

  private void resetToDefaults() {
    signedIn = true;
    userId = DEFAULT_USER_ID;
    email = DEFAULT_EMAIL;
    displayName = DEFAULT_DISPLAY_NAME;
    givenName = DEFAULT_GIVEN_NAME;
    familyName = DEFAULT_FAMILY_NAME;
    idToken = null;
    accessToken = DEFAULT_ACCESS_TOKEN;
    serverAuthCode = DEFAULT_SERVER_AUTH_CODE;
    scopes = DEFAULT_SCOPES;
    errorCode = 0;
    fidoAvailable = true;
    smsRetrieverActive = false;
    lastSmsMessage = null;
    authorized = false;
    pickerPolicy = "auto";
  }

  private void applyBaseline() {
    for (JSONObject entry : baseline) {
      try {
        apply(entry, true);
      } catch (JSONException e) {
        throw new IllegalArgumentException("invalid auth state: " + e.getMessage(), e);
      }
    }
  }

  /** Back to the defaults plus whatever the launch state set: what a fresh launch would show. */
  public synchronized void reset() {
    resetToDefaults();
    clearAppSignIn();
    applyBaseline();
  }

  /**
   * Sets any of the account and behaviour fields present in {@code c}; absent keys keep their
   * value. {@code userId}, {@code email}, {@code displayName}, {@code givenName},
   * {@code familyName}, {@code idToken}, {@code accessToken}, {@code serverAuthCode}, {@code
   * scopes} (an array), {@code signedIn}, {@code errorCode}, {@code fidoAvailable} and {@code
   * authorized} (a returning Sign in with Google user, for {@code filterByAuthorizedAccounts}). Changing
   * the account without giving an {@code idToken} rebuilds it, so the token's claims match the
   * account the app reads.
   */
  public synchronized void configure(JSONObject c) throws JSONException {
    boolean accountChanged = false;
    // Not "id": that is the control channel's request id, on every command.
    if (c.has("userId")) {
      userId = c.getString("userId");
      accountChanged = true;
    }
    if (c.has("email")) {
      email = c.getString("email");
      accountChanged = true;
    }
    if (c.has("displayName")) {
      displayName = c.getString("displayName");
      accountChanged = true;
    }
    if (c.has("givenName")) givenName = c.getString("givenName");
    if (c.has("familyName")) familyName = c.getString("familyName");
    if (accountChanged && !c.has("idToken")) idToken = null;
    if (c.has("idToken")) idToken = c.isNull("idToken") ? null : c.getString("idToken");
    if (c.has("accessToken")) accessToken = c.getString("accessToken");
    if (c.has("serverAuthCode")) serverAuthCode = c.getString("serverAuthCode");
    if (c.has("scopes")) {
      JSONArray array = c.getJSONArray("scopes");
      List<String> out = new java.util.ArrayList<>();
      for (int i = 0; i < array.length(); i++) out.add(array.getString(i));
      scopes = Collections.unmodifiableList(out);
    }
    if (c.has("signedIn")) signedIn = c.getBoolean("signedIn");
    if (c.has("errorCode")) errorCode = c.getInt("errorCode");
    if (c.has("fidoAvailable")) fidoAvailable = c.getBoolean("fidoAvailable");
    if (c.has("authorized")) authorized = c.getBoolean("authorized");
    if (c.has("signedIn") && !signedIn) authorized = false;
    if (c.has("picker")) {
      String policy = c.getString("picker");
      if (!policy.equals("auto") && !policy.equals("ask") && !policy.equals("cancel")) {
        throw new IllegalArgumentException("auth picker must be auto, ask or cancel, not " + policy);
      }
      pickerPolicy = policy;
    }
    if (c.has("appSignedIn")) {
      if (c.getBoolean("appSignedIn")) {
        if (!signedIn) {
          throw new IllegalArgumentException(
              "auth appSignedIn needs a signed-in device account: sign in first");
        }
        appSignIn();
      } else {
        clearAppSignIn();
      }
    }
  }

  /** The ID token: the configured one, else an unsigned-looking JWT for the current account. */
  String idToken() {
    String configured = idToken;
    if (configured != null) return configured;
    try {
      java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
      JSONObject claims =
          new JSONObject().put("sub", userId).put("email", email).put("name", displayName);
      return b64.encodeToString("{\"alg\":\"RS256\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8))
          + "."
          + b64.encodeToString(claims.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))
          + ".sim-sig";
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  public static GmsAuth install(Application app) {
    return install(app, (ee.schimke.composeai.simulator.Navigator) null);
  }

  /**
   * The app's {@link GmsAuth}, created if this is the first call for [app], with the device's
   * Google account registered for Credential Manager's Sign in with Google: before the
   * application starts, so a request from {@code Application.onCreate} or a startup provider finds
   * it. {@link #install(Application, ee.schimke.composeai.simulator.Navigator)} keeps it.
   */
  public static GmsAuth installEarly(Application app) {
    GmsAuth existing = active;
    if (existing != null && existing.context == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    GmsAuth instance = new GmsAuth(app, handler::post);
    active = instance;
    ee.schimke.composeai.simulator.PlayServicesData.register(STORE, instance.store());
    ee.schimke.composeai.simulator.Credentials.googleAccounts = instance.googleAccounts();
    return instance;
  }

  /**
   * Installs {@link GmsAuth} and registers a {@link
   * ee.schimke.composeai.simulator.Navigator.SystemUi} handler so launching the {@code
   * PendingIntent} from {@code beginSignIn}, {@code getSignInIntent}, or {@code
   * CredentialSavingClient} delivers an activity result back to the caller.
   */
  public static GmsAuth install(
      Application app, ee.schimke.composeai.simulator.Navigator navigator) {
    GmsAuth instance = installEarly(app);
    if (navigator != null) {
      navigator.addSystemUi(
          (intent, requestCode, requester) ->
              instance.handleSystemUi(intent, requestCode, requester, navigator::deliverResult));
    }
    return instance;
  }

  /**
   * Installs {@link GmsAuth} and registers its system-UI result handler through {@code context}.
   */
  public static GmsAuth install(
      Application app, ee.schimke.composeai.simulator.plugin.PluginSessionContext context) {
    GmsAuth instance = installEarly(app);
    if (context != null) {
      instance.setPickerSink(
          new PickerSink() {
            @Override
            public void deliver(android.app.Activity requester, int requestCode, int status) {}

            @Override
            public void event(JSONObject event) {
              context.emitEvent("prompt", event);
            }
          });
      context.addSystemUiHandler(
          (intent, requestCode, requester) ->
              instance.handleSystemUi(
                  intent, requestCode, requester, context::deliverActivityResult));
    }
    return instance;
  }

  @FunctionalInterface
  private interface ResultDeliverer {
    void deliver(android.app.Activity requester, int requestCode, int resultCode, Intent data);
  }

  private boolean handleSystemUi(
      Intent intent, int requestCode, android.app.Activity requester, ResultDeliverer deliverer) {
    if (intent == null) return false;
    String action = intent.getAction();
    if (ACTION_GOOGLE_SIGN_IN.equals(action)) {
      showPicker(
          requester,
          requestCode,
          new PickerSink() {
            @Override
            public void deliver(android.app.Activity activity, int code, int status) {
              if (activity == null) return;
              Intent data = new Intent(ACTION_GOOGLE_SIGN_IN);
              data.putExtra(EXTRA_SIGN_IN_STATUS, status);
              int resultCode =
                  status == 0
                      ? android.app.Activity.RESULT_OK
                      : android.app.Activity.RESULT_CANCELED;
              deliverer.deliver(activity, code, resultCode, data);
            }

            @Override
            public void event(JSONObject event) {
              PickerSink events = pickerSink;
              if (events != null) events.event(event);
            }
          });
      return true;
    }
    if (!ACTION_SIGN_IN_RESULT.equals(action) && !ACTION_CREDENTIAL_SAVE_RESULT.equals(action)) {
      return false;
    }
    if (requester != null) {
      boolean canceled = errorCode == STATUS_CANCELED;
      int resultCode =
          canceled ? android.app.Activity.RESULT_CANCELED : android.app.Activity.RESULT_OK;
      deliverer.deliver(requester, requestCode, resultCode, new Intent(action));
    }
    return true;
  }

  // ---- Sign in with Google through Credential Manager ----

  static final String GOOGLE_ID_PREFIX = "com.google.android.libraries.identity.googleid.";

  /**
   * The device's Google account for Credential Manager's {@code GetGoogleIdOption} and {@code
   * GetSignInWithGoogleOption}, as Play services' provider offers it: none while signed out;
   * with {@code filterByAuthorizedAccounts}, only once the account has signed in to this app (a
   * returning user), so an app's "sign in, else sign up" fallback is exercised; the ID token a
   * JWT for the request's server client id and nonce.
   */
  ee.schimke.composeai.simulator.Credentials.GoogleAccounts googleAccounts() {
    return new ee.schimke.composeai.simulator.Credentials.GoogleAccounts() {
      @Override
      public android.os.Bundle credential(android.os.Bundle option) {
        used = true;
        if (!signedIn) return null;
        boolean siwg = option != null && option.containsKey(GOOGLE_ID_PREFIX + "BUNDLE_KEY_GOOGLE_ID_TOKEN_SUBTYPE");
        String prefix = siwg ? GOOGLE_ID_PREFIX + "siwg." : GOOGLE_ID_PREFIX;
        if (!siwg
            && option != null
            && option.getBoolean(GOOGLE_ID_PREFIX + "BUNDLE_KEY_FILTER_BY_AUTHORIZED_ACCOUNTS", false)
            && !authorized) {
          return null;
        }
        String audience = option == null ? null : option.getString(prefix + "BUNDLE_KEY_SERVER_CLIENT_ID");
        String nonce = option == null ? null : option.getString(prefix + "BUNDLE_KEY_NONCE");
        authorized = true;
        android.os.Bundle data = new android.os.Bundle();
        data.putString(GOOGLE_ID_PREFIX + "BUNDLE_KEY_ID", email);
        data.putString(
            GOOGLE_ID_PREFIX + "BUNDLE_KEY_ID_TOKEN",
            idToken != null ? idToken : GoogleIdTokens.mint(userId, email, displayName, givenName, familyName, audience, nonce, context == null ? null : context.getPackageName()));
        data.putString(GOOGLE_ID_PREFIX + "BUNDLE_KEY_DISPLAY_NAME", displayName);
        data.putString(GOOGLE_ID_PREFIX + "BUNDLE_KEY_GIVEN_NAME", givenName);
        data.putString(GOOGLE_ID_PREFIX + "BUNDLE_KEY_FAMILY_NAME", familyName);
        return data;
      }

      @Override
      public String describe(android.os.Bundle credential) {
        return credential.getString(GOOGLE_ID_PREFIX + "BUNDLE_KEY_ID");
      }
    };
  }

  static GmsAuth installForTest(Context context, Executor main) {
    GmsAuth instance = new GmsAuth(context, main);
    active = instance;
    return instance;
  }

  public static GmsAuth current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  static GmsAuth getOrCreate(Context context) {
    GmsAuth cur = active;
    if (cur != null) return cur;
    Executor exec;
    try {
      Handler h = new Handler(Looper.getMainLooper());
      exec = h::post;
    } catch (RuntimeException e) {
      exec = Runnable::run;
    }
    GmsAuth created = new GmsAuth(context, exec);
    active = created;
    ee.schimke.composeai.simulator.PlayServicesData.register(STORE, created.store());
    return created;
  }

  // ---- Moving with the app's data ----

  /** This engine's name in {@code play-services.json}. */
  static final String STORE = "auth";

  /**
   * The device's Google account goes with the app's data every way it moves: a {@code restart} is
   * the same device, and a restore or reinstall is a phone the same person signs in to with the
   * same account, where the app's earlier grant ({@code authorized}) is still on the account. What
   * the test set to break sign-in ({@code errorCode}, FIDO, an SMS) is the old device's, not
   * moved.
   */
  PlayServicesData.Store store() {
    return new PlayServicesData.Store() {
      @Override
      public JSONObject save(PlayServicesData.Move move) throws JSONException {
        return saveAccount();
      }

      @Override
      public void load(JSONObject saved) throws JSONException {
        loadAccount(saved);
      }
    };
  }

  synchronized JSONObject saveAccount() throws JSONException {
    JSONObject out =
        new JSONObject()
            .put("signedIn", signedIn)
            .put("userId", userId)
            .put("email", email)
            .put("displayName", displayName)
            .put("givenName", givenName)
            .put("familyName", familyName)
            .put("accessToken", accessToken)
            .put("serverAuthCode", serverAuthCode)
            .put("scopes", new JSONArray(scopes))
            .put("authorized", authorized);
    if (idToken != null) out.put("idToken", idToken);
    return out;
  }

  synchronized void loadAccount(JSONObject saved) throws JSONException {
    JSONObject account = new JSONObject(saved.toString());
    // configure() rebuilds the token from the account unless one is given: keep that when none
    // was saved, and set signedIn last, since signing out also clears authorized.
    boolean savedSignedIn = account.optBoolean("signedIn", true);
    account.remove("signedIn");
    configure(account);
    signedIn = savedSignedIn;
    if (!savedSignedIn) authorized = false;
  }

  Executor mainExecutor() {
    return main;
  }

  Context context() {
    return context;
  }

  public boolean isSignedIn() {
    return signedIn;
  }

  public int errorCode() {
    return errorCode;
  }

  public boolean isFidoAvailable() {
    return fidoAvailable;
  }

  public void signOut() {
    this.signedIn = false;
  }

  /**
   * {@code GoogleSignInClient.signOut}: the app forgets its account; the device keeps it, so the
   * next sign-in offers it in the picker.
   */
  public void appSignOut() {
    clearAppSignIn();
  }

  /** {@code GoogleSignInClient.revokeAccess}: signs the app out and forgets its grant. */
  public void revokeAccess() {
    clearAppSignIn();
    this.authorized = false;
  }

  // ---- The app's own sign-in (legacy GoogleSignIn) ----

  /** Whether the app has signed in with the device's account: {@code getLastSignedInAccount}. */
  public boolean isAppSignedIn() {
    if (!signedIn) return false;
    String id = appAccountId();
    return id != null && id.equals(userId);
  }

  private String appAccountId() {
    if (context == null) return appAccountMemory;
    return asPlayServices(
        () -> {
          android.content.SharedPreferences prefs = signInPrefs();
          return prefs == null ? appAccountMemory : prefs.getString(PREF_DEFAULT_ACCOUNT, null);
        });
  }

  /**
   * Runs [io] as Play services' own work: outside the app's StrictMode policy, which a debug app
   * often sets to {@code penaltyDeath} for disk access on its main thread.
   */
  private static <T> T asPlayServices(java.util.function.Supplier<T> io) {
    android.os.StrictMode.ThreadPolicy policy = android.os.StrictMode.allowThreadDiskWrites();
    android.os.StrictMode.allowThreadDiskReads();
    try {
      return io.get();
    } finally {
      android.os.StrictMode.setThreadPolicy(policy);
    }
  }

  /** Records the device's account as the app's, where Play services' {@code Storage} keeps it. */
  synchronized void appSignIn() {
    authorized = true;
    android.content.SharedPreferences prefs =
        context == null ? null : asPlayServices(this::signInPrefs);
    if (prefs == null) {
      appAccountMemory = userId;
      return;
    }
    String json;
    try {
      json = accountJson().toString();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    asPlayServices(
        () ->
            prefs
                .edit()
                .putString(PREF_DEFAULT_ACCOUNT, userId)
                .putString(PREF_ACCOUNT_PREFIX + userId, json)
                .commit());
  }

  synchronized void clearAppSignIn() {
    appAccountMemory = null;
    if (context == null) return;
    asPlayServices(
        () -> {
          android.content.SharedPreferences prefs = signInPrefs();
          return prefs != null && prefs.edit().clear().commit();
        });
  }

  private android.content.SharedPreferences signInPrefs() {
    if (context == null) return null;
    try {
      return context.getSharedPreferences(SIGN_IN_PREFS, Context.MODE_PRIVATE);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** The app's account for {@code getLastSignedInAccount}: null until the app signed in. */
  Object buildAppSignInAccount(ClassLoader loader) {
    return isAppSignedIn() ? buildGoogleSignInAccount(loader) : null;
  }

  /**
   * {@code GoogleSignInClient.silentSignIn}: an app with an earlier grant gets the account again
   * without a picker, as Play services signs a returning user back in.
   */
  boolean silentSignIn() {
    if (!signedIn || (!isAppSignedIn() && !authorized)) return false;
    appSignIn();
    return true;
  }

  // ---- The account picker ----

  /** Where a picker request's result goes: the requesting activity, through the navigator. */
  interface PickerSink {
    /** The picker's outcome for [requester]: 0 with the account, else the failure's status. */
    void deliver(android.app.Activity requester, int requestCode, int status);

    void event(JSONObject event);
  }

  private static final class PickerRequest {
    final int id;
    final android.app.Activity requester;
    final int requestCode;
    final PickerSink sink;

    PickerRequest(int id, android.app.Activity requester, int requestCode, PickerSink sink) {
      this.id = id;
      this.requester = requester;
      this.requestCode = requestCode;
      this.sink = sink;
    }
  }

  void setPickerSink(PickerSink sink) {
    this.pickerSink = sink;
  }

  /**
   * The app started the sign-in intent: an error code answers at once, as does the {@code auto}
   * policy (the device's account, or cancelled when it has none) and {@code cancel}; {@code ask}
   * raises a {@code prompt} event, {@code kind: googleSignIn}, that {@code auth} {@code answer}
   * resolves.
   */
  synchronized void showPicker(android.app.Activity requester, int requestCode, PickerSink sink) {
    used = true;
    PickerRequest request = new PickerRequest(nextRequestId++, requester, requestCode, sink);
    if (errorCode != 0) {
      finish(request, errorCode, "error " + errorCode);
      return;
    }
    switch (pickerPolicy) {
      case "ask":
        waiting.add(request);
        sink.event(promptEvent(request, "waiting", null));
        return;
      case "cancel":
        finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
        return;
      default:
        if (signedIn) {
          appSignIn();
          finish(request, 0, "account");
        } else {
          finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
        }
    }
  }

  /**
   * Answers the waiting picker ({@code requestId}, else the oldest): {@code account} picks the
   * device's account (signed in first as {@code email} and the other account fields, when given:
   * adding an account in the picker), {@code cancel} backs out, a number fails with that status.
   */
  private synchronized JSONObject answer(JSONObject c) throws JSONException {
    PickerRequest request = null;
    int id = c.optInt("requestId", -1);
    for (java.util.Iterator<PickerRequest> it = waiting.iterator(); it.hasNext(); ) {
      PickerRequest r = it.next();
      if (id < 0 || r.id == id) {
        request = r;
        it.remove();
        break;
      }
    }
    if (request == null) {
      throw new IllegalArgumentException(
          "no Google sign-in picker is waiting" + (id < 0 ? "" : " with requestId " + id));
    }
    Object answer = c.get("answer");
    if (answer instanceof Number) {
      finish(request, ((Number) answer).intValue(), "error " + answer);
    } else if ("cancel".equals(answer)) {
      finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
    } else if ("account".equals(answer) || "pick".equals(answer)) {
      JSONObject account = new JSONObject(c.toString());
      for (String key : new String[] {"answer", "requestId", "id", "cmd", "full"}) {
        account.remove(key);
      }
      boolean wasSignedIn = signedIn;
      configure(account);
      signedIn = true;
      if (!wasSignedIn) errorCode = 0;
      appSignIn();
      finish(request, 0, "account");
    } else {
      waiting.add(0, request);
      throw new IllegalArgumentException(
          "auth answer must be account, cancel or a status code, not " + answer);
    }
    return new JSONObject().put("requestId", request.id).put("answer", answer);
  }

  private void finish(PickerRequest request, int status, String answer) {
    request.sink.deliver(request.requester, request.requestCode, status);
    request.sink.event(promptEvent(request, "answered", answer));
  }

  private JSONObject promptEvent(PickerRequest request, String state, String answer) {
    try {
      JSONObject event =
          new JSONObject()
              .put("kind", "googleSignIn")
              .put("requestId", request.id)
              .put("state", state)
              .put("accounts", accountsJson());
      if (answer != null) event.put("answer", answer);
      return event;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private JSONArray accountsJson() throws JSONException {
    JSONArray accounts = new JSONArray();
    if (signedIn) {
      accounts.put(
          new JSONObject().put("email", email).put("displayName", displayName).put("id", userId));
    }
    return accounts;
  }

  private JSONArray waitingJson() throws JSONException {
    JSONArray out = new JSONArray();
    for (PickerRequest request : waiting) {
      out.put(
          new JSONObject()
              .put("requestId", request.id)
              .put("kind", "googleSignIn")
              .put("accounts", accountsJson()));
    }
    return out;
  }

  /** The account has signed in to this app with Google: a returning user from now on. */
  void markAuthorized() {
    if (signedIn) authorized = true;
  }

  /** The app has asked for sign-in: a sign-in client, an account, a credential or FIDO. */
  private volatile boolean used;

  /** Marks that the app has called into sign-in. */
  void markUsed() {
    used = true;
  }

  /**
   * Whether the app is using sign-in this session, or listening for an SMS: its control panel's
   * "in use".
   */
  public boolean inUse() {
    return used || smsRetrieverActive;
  }

  public void markSmsRetrieverActive(boolean active) {
    this.smsRetrieverActive = active;
  }

  /** Broadcasts {@code SMS_RETRIEVED_ACTION} with the given OTP/SMS message. */
  public void injectSms(String message, ClassLoader loader) {
    this.lastSmsMessage = message;
    if (context == null) return;
    main.execute(
        () -> {
          Intent intent = new Intent(ACTION_SMS_RETRIEVED);
          intent.putExtra(EXTRA_SMS_MESSAGE, message);
          try {
            ClassLoader cl = loader != null ? loader : context.getClassLoader();
            Object st = GmsAuthTasks.status(cl, 0, "OK");
            if (st instanceof Parcelable) {
              intent.putExtra(EXTRA_STATUS, (Parcelable) st);
            }
          } catch (ReflectiveOperationException | RuntimeException ignored) {
          }
          context.sendBroadcast(intent);
        });
  }

  // ---- Reflection builders for GMS Auth / Identity types ----

  /** Constructs a {@code com.google.android.gms.auth.api.signin.GoogleSignInAccount}. */
  Object buildGoogleSignInAccount(ClassLoader loader) {
    if (!signedIn) return null;
    try {
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.auth.api.signin.GoogleSignInAccount", false, loader);
      // Preferred: GoogleSignInAccount.zaa / fromJsonString(String)
      try {
        Method fromJson = cls.getDeclaredMethod("zab", String.class);
        fromJson.setAccessible(true);
        return fromJson.invoke(null, accountJson().toString());
      } catch (NoSuchMethodException ignored) {
      }
      try {
        Method fromJson = cls.getMethod("fromJsonString", String.class);
        return fromJson.invoke(null, accountJson().toString());
      } catch (NoSuchMethodException ignored) {
      }
      // Fallback: test mirror constructor(id, email, displayName, idToken)
      for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
        if (ctor.getParameterCount() == 4) {
          ctor.setAccessible(true);
          return ctor.newInstance(userId, email, displayName, idToken());
        }
      }
    } catch (ReflectiveOperationException | JSONException e) {
      unbuilt("GoogleSignInAccount", e);
    }
    unbuilt("GoogleSignInAccount", null);
    return null;
  }

  /** Constructs a {@code com.google.android.gms.auth.api.identity.SignInCredential}. */
  Object buildSignInCredential(ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.auth.api.identity.SignInCredential", false, loader);
      for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
        Class<?>[] p = ctor.getParameterTypes();
        if (p.length == 9) {
          ctor.setAccessible(true);
          return ctor.newInstance(
              email, displayName, givenName, familyName, (Uri) null, null, idToken(), null, null);
        }
        if (p.length == 4) {
          ctor.setAccessible(true);
          return ctor.newInstance(email, displayName, idToken(), null);
        }
      }
    } catch (ReflectiveOperationException e) {
      unbuilt("SignInCredential", e);
    }
    unbuilt("SignInCredential", null);
    return null;
  }

  /** Constructs a {@code com.google.android.gms.auth.api.identity.BeginSignInResult}. */
  Object buildBeginSignInResult(ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.auth.api.identity.BeginSignInResult", false, loader);
      PendingIntent pi =
          context != null
              ? PendingIntent.getActivity(
                  context, 0, new Intent(ACTION_SIGN_IN_RESULT), PendingIntent.FLAG_IMMUTABLE)
              : null;
      Constructor<?> ctor = cls.getDeclaredConstructor(PendingIntent.class);
      ctor.setAccessible(true);
      return ctor.newInstance(pi);
    } catch (ReflectiveOperationException e) {
      unbuilt("BeginSignInResult", e);
      return null;
    }
  }

  /** Constructs a {@code com.google.android.gms.auth.api.identity.AuthorizationResult}. */
  Object buildAuthorizationResult(ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.auth.api.identity.AuthorizationResult", false, loader);
      Object account = buildGoogleSignInAccount(loader);
      for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
        Class<?>[] p = ctor.getParameterTypes();
        if (p.length == 6 && p[0] == String.class && p[1] == String.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(
              serverAuthCode,
              accessToken,
              idToken(),
              scopes,
              account,
              null);
        }
        if (p.length == 3 && p[0] == String.class && p[1] == String.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(serverAuthCode, accessToken, idToken());
        }
      }
    } catch (ReflectiveOperationException e) {
      unbuilt("AuthorizationResult", e);
    }
    unbuilt("AuthorizationResult", null);
    return null;
  }

  /** Constructs a {@code com.google.android.gms.auth.api.identity.SavePasswordResult}. */
  Object buildSavePasswordResult(ClassLoader loader) {
    return buildPendingIntentResult(
        loader,
        "com.google.android.gms.auth.api.identity.SavePasswordResult",
        ACTION_CREDENTIAL_SAVE_RESULT);
  }

  /** Constructs a {@code com.google.android.gms.auth.api.identity.SaveAccountLinkingTokenResult}. */
  Object buildSaveAccountLinkingTokenResult(ClassLoader loader) {
    return buildPendingIntentResult(
        loader,
        "com.google.android.gms.auth.api.identity.SaveAccountLinkingTokenResult",
        ACTION_CREDENTIAL_SAVE_RESULT);
  }

  private Object buildPendingIntentResult(ClassLoader loader, String className, String action) {
    try {
      Class<?> cls = Class.forName(className, false, loader);
      PendingIntent pi =
          context != null
              ? PendingIntent.getActivity(
                  context, 0, new Intent(action), PendingIntent.FLAG_IMMUTABLE)
              : null;
      Constructor<?> ctor = cls.getDeclaredConstructor(PendingIntent.class);
      ctor.setAccessible(true);
      return ctor.newInstance(pi);
    } catch (ReflectiveOperationException e) {
      unbuilt(className.substring(className.lastIndexOf('.') + 1), e);
      return null;
    }
  }

  private static final java.util.Set<String> warned =
      java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

  /**
   * Says once, on stderr, that a Play services type could not be built (a newer or obfuscated
   * {@code play-services-auth} than these reflection paths know): the app then gets null, which
   * would otherwise look like no account rather than a simulator gap.
   */
  private static void unbuilt(String type, Throwable cause) {
    if (!warned.add(type)) return;
    System.err.println(
        "android-simulator: auth could not build "
            + type
            + (cause == null ? " (no constructor it knows)" : " (" + cause + ")")
            + "; the app gets null");
  }

  private JSONObject accountJson() throws JSONException {
    JSONObject json = new JSONObject();
    json.put("id", userId);
    json.put("tokenId", idToken());
    json.put("email", email);
    json.put("displayName", displayName);
    json.put("givenName", givenName);
    json.put("familyName", familyName);
    json.put("expirationTime", System.currentTimeMillis() / 1000L + 3600L);
    json.put("obfuscatedIdentifier", userId);
    json.put("grantedScopes", new JSONArray(scopes));
    return json;
  }

  // ---- Control-channel command ("auth") ----

  /**
   * The {@code auth} control command. {@code action}: {@code signIn} (signs in, and sets any account
   * field given), {@code signOut}, {@code sms} ({@code message}), {@code clear} (as a fresh
   * launch: the defaults plus the launch state), or none, to {@link #configure} the fields given.
   * Every reply is {@link #describe}; {@code "full": true} adds the tokens and scopes.
   */
  public JSONObject command(JSONObject c) throws JSONException {
    if (c.has("answer")) {
      JSONObject answered = answer(c);
      JSONObject out = describe(c.optBoolean("full", false));
      out.put("answered", answered);
      return out;
    }
    apply(c, false);
    return describe(c.optBoolean("full", false));
  }

  /**
   * One {@code auth} entry, from the control channel or the launch state: the same {@code action}s
   * mean the same thing in both. At launch ({@code baseline}) an action that only makes sense
   * against a running app ({@code sms}, {@code clear}) is an error rather than skipped.
   */
  private void apply(JSONObject c, boolean baseline) throws JSONException {
    String action = c.optString("action", "");
    if (baseline && (action.equals("sms") || action.equals("clear") || action.equals("reset"))) {
      throw new IllegalArgumentException(
          "auth action '" + action + "' cannot be part of the launch state; send it as a command");
    }
    switch (action) {
      case "signIn":
        signedIn = true;
        errorCode = 0;
        configure(c);
        break;
      case "signOut":
        configure(c);
        signedIn = false;
        authorized = false;
        break;
      case "appSignOut":
        configure(c);
        clearAppSignIn();
        break;
      case "sms":
        injectSms(c.getString("message"), null);
        break;
      case "clear":
      case "reset":
        reset();
        break;
      case "":
        configure(c);
        break;
      default:
        throw new IllegalArgumentException(
            "auth action must be signIn, signOut, appSignOut, sms, clear or empty, not '" + action + "'");
    }
  }

  public JSONObject describe() throws JSONException {
    return describe(false);
  }

  public JSONObject describe(boolean full) throws JSONException {
    JSONObject out = new JSONObject();
    out.put("signedIn", signedIn);
    if (signedIn || full) {
      out.put("userId", userId);
      out.put("email", email);
      out.put("displayName", displayName);
      out.put("authorized", authorized);
    }
    out.put("appSignedIn", isAppSignedIn());
    out.put("picker", pickerPolicy);
    if (!waiting.isEmpty()) out.put("waiting", waitingJson());
    if (full) {
      out.put("givenName", givenName);
      out.put("familyName", familyName);
      out.put("idToken", idToken());
      out.put("accessToken", accessToken);
      out.put("serverAuthCode", serverAuthCode);
      out.put("scopes", new JSONArray(scopes));
    }
    out.put("errorCode", errorCode);
    out.put("fidoAvailable", fidoAvailable);
    out.put("smsRetrieverActive", smsRetrieverActive);
    if (lastSmsMessage != null) out.put("lastSmsMessage", lastSmsMessage);
    return out;
  }
}
