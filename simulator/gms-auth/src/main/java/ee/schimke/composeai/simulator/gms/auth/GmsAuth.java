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

  /** {@code SignInClient.getPhoneNumberHintIntent}'s sheet, in place of Play services'. */
  public static final String ACTION_PHONE_NUMBER_HINT =
      "ee.schimke.composeai.simulator.gms.auth.PHONE_NUMBER_HINT";

  /** The phone number hint's result extra: the number picked, in E.164. */
  static final String EXTRA_PHONE_NUMBER = "phone_number_hint_result";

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
  /** What the app is listening for: {@code retriever}, {@code consent}, or null. */
  private volatile String smsMode;
  /** {@code startSmsUserConsent}'s sender, or null for any. */
  private volatile String consentSender;
  /** How long a retriever or User Consent listens before it times out, as on a device. */
  static final long SMS_TIMEOUT_MS = 5 * 60 * 1000;
  /** {@code CommonStatusCodes.TIMEOUT}. */
  static final int STATUS_TIMEOUT = 15;
  /** Which listen the pending timeout is for: a newer start or a match replaces it. */
  private final java.util.concurrent.atomic.AtomicLong smsListen =
      new java.util.concurrent.atomic.AtomicLong();

  /** How the User Consent dialog is answered: {@code allow} (the default) or {@code deny}. */
  private volatile String smsConsentAnswer = "allow";

  /** {@code SmsRetriever.SMS_RETRIEVED_ACTION}'s consent extra: the intent the app starts. */
  public static final String EXTRA_CONSENT_INTENT =
      "com.google.android.gms.auth.api.phone.EXTRA_CONSENT_INTENT";
  /** The consent dialog's action (Play services' own activity on a device). */
  static final String ACTION_SMS_CONSENT = "com.google.android.gms.auth.api.phone.ACTION_USER_CONSENT";

  /** How the phone number hint is answered: {@code pick} (the device's number) or {@code cancel}. */
  private volatile String phoneHintAnswer = "pick";

  /**
   * The scopes each account (by user id) granted the app through {@code AuthorizationClient}, after
   * its consent: another account has its own, and they move with the device's account.
   */
  private final java.util.Map<String, java.util.Set<String>> grants = new java.util.HashMap<>();

  /** Each {@code authorize} resolution's scopes, by its request id, granted when it is consented. */
  private final java.util.Map<Integer, List<String>> pendingGrants = new java.util.HashMap<>();

  /** The account (user id) that consented to each resolution, when the picker completed it. */
  private final java.util.Map<Integer, String> grantUsers = new java.util.HashMap<>();

  private int nextGrantRequest = 1;

  /** The resolution's request id, on its intent and on the picker's result. */
  static final String EXTRA_GRANT_REQUEST = "ee.schimke.composeai.simulator.gms.auth.GRANT_REQUEST";

  /** The account has signed in to this app with Google before: {@code filterByAuthorizedAccounts}. */
  private volatile boolean authorized;

  /**
   * The OAuth web clients registered for this app (its package and signing certificate) in their
   * Google Cloud project, as Sign in with Google's {@code serverClientId} must name one; null for
   * any (the default). Play services 26.48 answers an unregistered one with no credential ({@code
   * GetGoogleIdOption}) or "[16] Account reauth failed." after the account chooser ({@code
   * GetSignInWithGoogleOption}).
   */
  private volatile List<String> serverClientIds;

  /**
   * The device's other Google accounts, after the current one (the fields above): each {@code
   * userId}, {@code email}, {@code displayName}, {@code givenName}, {@code familyName} and its own
   * {@code authorized}. The picker offers them all; the one picked becomes the current account.
   */
  private final List<JSONObject> others = new java.util.ArrayList<>();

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
    ee.schimke.composeai.simulator.SimulatorHooks.addPrivacyCanaryListener(
        (canaryEmail, canaryName, advertisingId) -> {
          if (canaryEmail != null && !canaryEmail.isEmpty()) this.email = canaryEmail;
          if (canaryName != null && !canaryName.isEmpty()) {
            this.displayName = canaryName;
            int sp = canaryName.indexOf(' ');
            this.givenName = sp > 0 ? canaryName.substring(0, sp) : canaryName;
            this.familyName = sp > 0 ? canaryName.substring(sp + 1) : "";
          }
        });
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
    serverClientIds = null; // every client registered, as on a fresh launch
    errorCode = 0;
    phoneHintAnswer = "pick";
    synchronized (this) {
      grants.clear();
      pendingGrants.clear();
      grantUsers.clear();
      voidedGrants.clear();
    }
    fidoAvailable = true;
    smsRetrieverActive = false;
    lastSmsMessage = null;
    // No listener, and any pending timeout of the old one ignored.
    smsMode = null;
    consentSender = null;
    smsListen.incrementAndGet();
    smsConsentAnswer = "allow";
    authorized = false;
    pickerPolicy = "auto";
    others.clear();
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
    if (c.has("phoneHint")) {
      String answer = c.getString("phoneHint");
      if (!answer.equals("pick") && !answer.equals("cancel")) {
        throw new IllegalArgumentException("auth phoneHint is pick or cancel, not " + answer);
      }
      phoneHintAnswer = answer;
    }
    if (c.has("signedIn")) signedIn = c.getBoolean("signedIn");
    if (c.has("errorCode")) errorCode = c.getInt("errorCode");
    if (c.has("fidoAvailable")) fidoAvailable = c.getBoolean("fidoAvailable");
    if (c.has("authorized")) authorized = c.getBoolean("authorized");
    if (c.has("serverClientIds")) {
      if (c.isNull("serverClientIds")) {
        serverClientIds = null;
      } else {
        JSONArray array = c.getJSONArray("serverClientIds");
        List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < array.length(); i++) out.add(array.getString(i));
        serverClientIds = Collections.unmodifiableList(out);
      }
    }
    if (c.has("smsConsent")) {
      String answer = c.getString("smsConsent");
      if (!answer.equals("allow") && !answer.equals("deny")) {
        throw new IllegalArgumentException("auth smsConsent is allow or deny, not " + answer);
      }
      smsConsentAnswer = answer;
    }
    if (c.has("signedIn") && !signedIn) authorized = false;
    if (c.has("accounts")) setAccounts(c.getJSONArray("accounts"));
    // A control panel sends its empty boxes back: nothing to add or remove.
    if (given(c, "addAccount")) addAccount(accountArg(c.get("addAccount")));
    if (given(c, "removeAccount")) removeAccount(emailArg(c.get("removeAccount")));
    if (given(c, "selectAccount")) selectAccount(emailArg(c.get("selectAccount")));
    if (c.has("picker")) {
      String policy = c.getString("picker");
      if (!policy.equals("auto") && !policy.equals("ask") && !policy.equals("cancel")) {
        throw new IllegalArgumentException("auth picker must be auto, ask or cancel, not " + policy);
      }
      pickerPolicy = policy;
    }
    if (c.has("appSignedIn")) {
      Object value = c.get("appSignedIn");
      if (value instanceof String) {
        // An account's email: the app signed in with that account, which becomes current.
        String address = (String) value;
        if (!hasAccount(address)) addAccount(new JSONObject().put("email", address));
        selectAccount(address);
        appSignIn();
      } else if (c.getBoolean("appSignedIn")) {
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
    return unsignedToken(userId, email, displayName);
  }

  private static String unsignedToken(String sub, String mail, String name) {
    try {
      java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
      JSONObject claims = new JSONObject().put("sub", sub).put("email", mail).put("name", name);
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
    ee.schimke.composeai.simulator.SmsMessages.playServices = instance::onIncomingSms;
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
      instance.screenStarter = context::startSystemScreen;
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
    if (ACTION_SMS_CONSENT.equals(action)) {
      // Play services' "Allow <app> to read the below message and enter the code?": answered as
      // auth smsConsent says, the message the result's EXTRA_SMS_MESSAGE.
      boolean allow = "allow".equals(smsConsentAnswer);
      if (requester != null && requestCode >= 0) {
        Intent data = allow ? new Intent().putExtra(EXTRA_SMS_MESSAGE, intent.getStringExtra(EXTRA_SMS_MESSAGE)) : null;
        deliverer.deliver(
            requester,
            requestCode,
            allow ? android.app.Activity.RESULT_OK : android.app.Activity.RESULT_CANCELED,
            data);
      }
      return true;
    }
    if (ACTION_GOOGLE_SIGN_IN.equals(action)) {
      showPicker(
          requester,
          requestCode,
          intent.getIntExtra(EXTRA_GRANT_REQUEST, -1),
          new PickerSink() {
            @Override
            public void deliver(android.app.Activity activity, int code, int status) {
              if (activity == null) return;
              Intent data = new Intent(ACTION_GOOGLE_SIGN_IN);
              data.putExtra(EXTRA_SIGN_IN_STATUS, status);
              if (intent.hasExtra(EXTRA_GRANT_REQUEST)) {
                int grantRequest = intent.getIntExtra(EXTRA_GRANT_REQUEST, -1);
                data.putExtra(EXTRA_GRANT_REQUEST, grantRequest);
              }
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

            @Override
            public PickerScreen showScreen(int requestId) {
              ScreenStarter starter = screenStarter;
              if (starter == null || requester == null) return null;
              GoogleAccountPickerActivity screen =
                  new GoogleAccountPickerActivity(GmsAuth.this, requestId);
              return starter.start(screen, intent, requester, requestCode) ? screen : null;
            }
          });
      return true;
    }
    if (ACTION_PHONE_NUMBER_HINT.equals(action)) {
      // Play services' "Choose a phone number" sheet: answered as auth phoneHint says. Picking
      // shares the device's number (telephony phoneNumber); backing out ends it with CANCELED,
      // which getPhoneNumberFromIntent throws.
      String number = "pick".equals(phoneHintAnswer) ? devicePhoneNumber() : null;
      if (requester != null && requestCode >= 0) {
        Intent data = new Intent(ACTION_PHONE_NUMBER_HINT);
        if (number != null) {
          data.putExtra(EXTRA_PHONE_NUMBER, number);
        } else {
          data.putExtra(EXTRA_SIGN_IN_STATUS, STATUS_CANCELED);
        }
        deliverer.deliver(
            requester,
            requestCode,
            number != null ? android.app.Activity.RESULT_OK : android.app.Activity.RESULT_CANCELED,
            data);
      }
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
      public String account() {
        return signedIn ? email : null;
      }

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
        if (!registered(audience)) return null;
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

      @Override
      public String refusal(android.os.Bundle option) {
        if (!signedIn || option == null) return null;
        boolean siwg = option.containsKey(GOOGLE_ID_PREFIX + "BUNDLE_KEY_GOOGLE_ID_TOKEN_SUBTYPE");
        String prefix = siwg ? GOOGLE_ID_PREFIX + "siwg." : GOOGLE_ID_PREFIX;
        if (registered(option.getString(prefix + "BUNDLE_KEY_SERVER_CLIENT_ID"))) return null;
        return siwg ? "reauth" : "unregistered";
      }
    };
  }

  /** Whether [serverClientId] is one of the app's registered web clients (any, by default). */
  private boolean registered(String serverClientId) {
    List<String> known = serverClientIds;
    return known == null || (serverClientId != null && known.contains(serverClientId));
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
    if (!grants.isEmpty()) {
      JSONObject saved = new JSONObject();
      for (java.util.Map.Entry<String, java.util.Set<String>> e : grants.entrySet()) {
        saved.put(e.getKey(), new JSONArray(e.getValue()));
      }
      out.put("grants", saved);
    }
    if (idToken != null) out.put("idToken", idToken);
    if (!others.isEmpty()) out.put("others", new JSONArray(others));
    return out;
  }

  synchronized void loadAccount(JSONObject saved) throws JSONException {
    JSONObject account = new JSONObject(saved.toString());
    // configure() rebuilds the token from the account unless one is given: keep that when none
    // was saved, and set signedIn last, since signing out also clears authorized.
    boolean savedSignedIn = account.optBoolean("signedIn", true);
    account.remove("signedIn");
    JSONArray savedOthers = (JSONArray) account.remove("others");
    JSONObject savedGrants = (JSONObject) account.remove("grants");
    configure(account);
    grants.clear();
    if (savedGrants != null) {
      for (java.util.Iterator<String> it = savedGrants.keys(); it.hasNext(); ) {
        String user = it.next();
        JSONArray scopesArray = savedGrants.getJSONArray(user);
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        for (int i = 0; i < scopesArray.length(); i++) set.add(scopesArray.getString(i));
        grants.put(user, set);
      }
    }
    others.clear();
    if (savedOthers != null) {
      for (int i = 0; i < savedOthers.length(); i++) others.add(savedOthers.getJSONObject(i));
    }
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

  /**
   * {@code GoogleSignInClient.revokeAccess}: signs the app out and forgets the grant of the account
   * it signed in with (the current account's, when it is signed out).
   */
  public synchronized void revokeAccess() {
    JSONObject app = appAccount();
    String revoked = app == null ? userId : app.optString("userId", userId);
    grants.remove(revoked);
    voidResolutionsOf(java.util.Set.of(revoked), false);
    clearAppSignIn();
    if (app == null || app.optString("userId").equals(userId)) {
      this.authorized = false;
      return;
    }
    try {
      app.put("authorized", false);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---- The app's own sign-in (legacy GoogleSignIn) ----

  /** Whether the app has signed in with the device's account: {@code getLastSignedInAccount}. */
  public boolean isAppSignedIn() {
    return appAccount() != null;
  }

  /** The device account the app signed in with, while the device still has it; else null. */
  synchronized JSONObject appAccount() {
    if (!signedIn) return null;
    String id = appAccountId();
    if (id == null) return null;
    try {
      if (id.equals(userId)) return currentAccount();
      for (JSONObject other : others) if (id.equals(other.optString("userId"))) return other;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return null;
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
    JSONObject account = appAccount();
    if (account == null) return null;
    if (account.optString("userId").equals(userId)) return buildGoogleSignInAccount(loader);
    try {
      return buildGoogleSignInAccount(
          loader,
          account,
          unsignedToken(
              account.getString("userId"),
              account.getString("email"),
              account.optString("displayName")));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * {@code GoogleSignInClient.silentSignIn}: an app with an earlier grant gets the account again
   * without a picker, as Play services signs a returning user back in.
   */
  synchronized boolean silentSignIn() {
    if (isAppSignedIn()) return true; // the app keeps the account it signed in with
    if (!signedIn || !authorized) return false;
    appSignIn();
    return true;
  }

  // ---- The device's accounts ----

  private static final String[] ACCOUNT_KEYS = {
    "userId", "email", "displayName", "givenName", "familyName"
  };

  /** An account's fields from a command: those of {@link #ACCOUNT_KEYS} that it has. */
  private static JSONObject accountFields(JSONObject c) throws JSONException {
    JSONObject out = new JSONObject();
    for (String key : ACCOUNT_KEYS) if (c.has(key)) out.put(key, c.get(key));
    if (c.has("authorized")) out.put("authorized", c.getBoolean("authorized"));
    if (!out.has("email")) throw new IllegalArgumentException("an account needs an email");
    return out;
  }

  /** {@code addAccount}'s value: an email, or an account object. */
  private static JSONObject accountArg(Object value) throws JSONException {
    if (value instanceof JSONObject) return accountFields((JSONObject) value);
    return new JSONObject().put("email", String.valueOf(value));
  }

  private static boolean given(JSONObject c, String key) {
    Object value = c.opt(key);
    if (value == null || value == JSONObject.NULL) return false;
    return !(value instanceof String) || !((String) value).trim().isEmpty();
  }

  private static String emailArg(Object value) throws JSONException {
    if (value instanceof JSONObject) return ((JSONObject) value).getString("email");
    return String.valueOf(value);
  }

  private boolean isCurrent(String address) {
    return signedIn && address.equalsIgnoreCase(email);
  }

  private int otherIndex(String address) {
    for (int i = 0; i < others.size(); i++) {
      if (address.equalsIgnoreCase(others.get(i).optString("email"))) return i;
    }
    return -1;
  }

  boolean hasAccount(String address) {
    return isCurrent(address) || otherIndex(address) >= 0;
  }

  /** A user id no account on the device has. */
  private String newUserId() {
    java.util.Set<String> taken = new java.util.HashSet<>(retiredIds);
    // The app's saved account, even one that left the device, so no new account inherits it.
    String appId = appAccountId();
    if (appId != null) taken.add(appId);
    if (signedIn) taken.add(userId);
    for (JSONObject other : others) taken.add(other.optString("userId"));
    for (int n = 1; ; n++) {
      String id = "sim-google-user-" + n;
      if (!taken.contains(id)) return id;
    }
  }

  /** A name for an account given only its email: {@code ada.lovelace@…} is Ada Lovelace. */
  private static String[] namesFor(String address) {
    String local = address.contains("@") ? address.substring(0, address.indexOf('@')) : address;
    String[] parts = local.split("[._+-]+");
    StringBuilder display = new StringBuilder();
    for (String part : parts) {
      if (part.isEmpty()) continue;
      if (display.length() > 0) display.append(' ');
      display.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
    }
    String name = display.length() == 0 ? address : display.toString();
    int space = name.indexOf(' ');
    return new String[] {
      name, space < 0 ? name : name.substring(0, space), space < 0 ? "" : name.substring(space + 1)
    };
  }

  /**
   * Adds an account to the device, as Settings › Accounts or the picker's "add account" does: the
   * current account when the device had none, else one more the picker offers. An email the
   * device has already updates that account. Fields not given are made from the email.
   */
  synchronized void addAccount(JSONObject account) throws JSONException {
    String address = account.getString("email");
    int index = otherIndex(address);
    if (isCurrent(address)) {
      configure(account);
      return;
    }
    if (index >= 0) {
      JSONObject existing = others.get(index);
      for (java.util.Iterator<String> keys = account.keys(); keys.hasNext(); ) {
        String key = keys.next();
        existing.put(key, account.get(key));
      }
      return;
    }
    String[] names = namesFor(address);
    JSONObject full =
        new JSONObject()
            .put("userId", account.has("userId") ? account.getString("userId") : newUserId())
            .put("email", address)
            .put("displayName", account.optString("displayName", names[0]))
            .put("givenName", account.optString("givenName", names[1]))
            .put("familyName", account.optString("familyName", names[2]))
            .put("authorized", account.optBoolean("authorized", false));
    if (!signedIn) {
      becomeCurrent(full);
    } else {
      others.add(full);
    }
  }

  /**
   * Removes an account from the device. Removing the current one signs the app out of it and makes
   * the next account current, or leaves the device signed out when it was the last.
   */
  synchronized void removeAccount(String address) throws JSONException {
    try {
      removeAccountKeepingGrants(address);
    } finally {
      pruneGrants();
    }
  }

  /** Forgets the grants of user ids no account on the device holds, so a reused id has none. */
  private synchronized void pruneGrants() {
    java.util.Set<String> held = new java.util.HashSet<>();
    if (signedIn) held.add(userId);
    for (JSONObject other : others) held.add(other.optString("userId"));
    grants.keySet().retainAll(held);
    // A resolution its account consented to, the account gone before the app read it: voided, so
    // it cannot grant a reused id.
    voidResolutionsOf(held, true);
  }

  /**
   * Voids the consented resolutions of the user ids in [users] ([except]: of every id not in
   * them): their results fail rather than grant, as after the account's grant was revoked.
   */
  private void voidResolutionsOf(java.util.Set<String> users, boolean except) {
    for (java.util.Iterator<java.util.Map.Entry<Integer, String>> it = grantUsers.entrySet().iterator();
        it.hasNext(); ) {
      java.util.Map.Entry<Integer, String> e = it.next();
      if (users.contains(e.getValue()) != except) {
        pendingGrants.remove(e.getKey());
        voidedGrants.add(e.getKey());
        it.remove();
      }
    }
  }

  /** Resolutions whose consenting account left the device before the app read their result. */
  private final java.util.Set<Integer> voidedGrants = new java.util.HashSet<>();

  /** Whether resolution [requestId] was voided (its account removed); forgets it. */
  synchronized boolean takeVoidedGrant(int requestId) {
    return voidedGrants.remove(requestId);
  }

  private void removeAccountKeepingGrants(String address) throws JSONException {
    JSONObject app = appAccount();
    if (app != null && address.equalsIgnoreCase(app.optString("email"))) clearAppSignIn();
    if (isCurrent(address)) {
      if (others.isEmpty()) {
        signedIn = false;
        authorized = false;
      } else {
        becomeCurrent(others.remove(0));
      }
      return;
    }
    int index = otherIndex(address);
    if (index < 0) throw new IllegalArgumentException("the device has no account " + address);
    others.remove(index);
  }

  /** Makes [address] the current account: the one sign-in hands out and the reply reports. */
  synchronized void selectAccount(String address) throws JSONException {
    if (isCurrent(address)) return;
    int index = otherIndex(address);
    if (index < 0) throw new IllegalArgumentException("the device has no account " + address);
    JSONObject next = others.remove(index);
    if (signedIn) others.add(0, currentAccount());
    becomeCurrent(next);
  }

  /**
   * Replaces every account: the first is the current one; none signs the device out. An account
   * the device already had keeps its user id and grant; the app's sign-in ends if its account is
   * not among them, and no new account takes the id of one that left.
   */
  private void setAccounts(JSONArray accounts) throws JSONException {
    JSONObject app = appAccount();
    java.util.Map<String, JSONObject> before = new java.util.HashMap<>();
    if (signedIn) before.put(email.toLowerCase(java.util.Locale.ROOT), currentAccount());
    for (JSONObject other : others) {
      before.put(other.optString("email").toLowerCase(java.util.Locale.ROOT), other);
    }
    for (JSONObject old : before.values()) retiredIds.add(old.optString("userId"));
    String appId = appAccountId();
    if (appId != null) retiredIds.add(appId);
    others.clear();
    signedIn = false;
    authorized = false;
    try {
      for (int i = 0; i < accounts.length(); i++) {
        JSONObject account = accountArg(accounts.get(i));
        JSONObject old = before.get(account.getString("email").toLowerCase(java.util.Locale.ROOT));
        if (old != null) {
          if (!account.has("userId")) account.put("userId", old.optString("userId"));
          if (!account.has("authorized")) {
            account.put("authorized", old.optBoolean("authorized", false));
          }
        }
        addAccount(account);
      }
    } finally {
      retiredIds.clear();
    }
    if (app != null && !hasAccount(app.optString("email"))) clearAppSignIn();
    pruneGrants();
  }

  /** While {@link #setAccounts} runs: ids of the accounts being replaced, which new ones avoid. */
  private final java.util.Set<String> retiredIds = new java.util.HashSet<>();

  private JSONObject currentAccount() throws JSONException {
    return new JSONObject()
        .put("userId", userId)
        .put("email", email)
        .put("displayName", displayName)
        .put("givenName", givenName)
        .put("familyName", familyName)
        .put("authorized", authorized);
  }

  private void becomeCurrent(JSONObject account) throws JSONException {
    userId = account.getString("userId");
    email = account.getString("email");
    displayName = account.optString("displayName", email);
    givenName = account.optString("givenName", "");
    familyName = account.optString("familyName", "");
    authorized = account.optBoolean("authorized", false);
    idToken = null;
    signedIn = true;
  }

  // ---- The account picker ----

  /** Where a picker request's result goes: the requesting activity, through the navigator. */
  interface PickerSink {
    /** The picker's outcome for [requester]: 0 with the account, else the failure's status. */
    void deliver(android.app.Activity requester, int requestCode, int status);

    /**
     * Shows the picker on the device for request [requestId], or returns null when there is no
     * screen to show it on (the request then waits for {@code auth} {@code answer} alone).
     */
    default PickerScreen showScreen(int requestId) {
      return null;
    }

    void event(JSONObject event);
  }

  /** The picker drawn on the device: it finishes with the outcome, which goes to the app. */
  interface PickerScreen {
    void complete(int status);

    /**
     * Turns the chooser into the consent step for [account] (its {@code email} and {@code
     * displayName}): the account has not signed in to this app before.
     */
    default void showConsent(JSONObject account) {}
  }

  /** What Google tells the person it shares with the app on first sign-in, in its order. */
  static final String[] CONSENT_SHARES = {
    "name", "email address", "language preference", "profile picture"
  };

  private static final class PickerRequest {
    final int id;
    final android.app.Activity requester;
    final int requestCode;
    final PickerSink sink;
    PickerScreen screen;

    /** The account picked, waiting on the consent step; null while choosing. */
    JSONObject consentFor;

    /** The {@code authorize} resolution this picker answers, or -1. */
    int grantRequest = -1;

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

  /** Puts a screen of the simulator's over the app: {@code startSystemScreen}. */
  interface ScreenStarter {
    boolean start(
        android.app.Activity screen,
        Intent request,
        android.app.Activity requester,
        int requestCode);
  }

  private volatile ScreenStarter screenStarter;

  /**
   * The app started the sign-in intent: an error code answers at once, as does the {@code auto}
   * policy (the device's account, or cancelled when it has none) and {@code cancel}; {@code ask}
   * raises a {@code prompt} event, {@code kind: googleSignIn}, that {@code auth} {@code answer}
   * resolves.
   */
  synchronized void showPicker(android.app.Activity requester, int requestCode, PickerSink sink) {
    showPicker(requester, requestCode, -1, sink);
  }

  /** [grantRequest]: the {@code authorize} resolution the picker answers, or -1. */
  synchronized void showPicker(
      android.app.Activity requester, int requestCode, int grantRequest, PickerSink sink) {
    used = true;
    PickerRequest request = new PickerRequest(nextRequestId++, requester, requestCode, sink);
    request.grantRequest = grantRequest;
    if (errorCode != 0) {
      finish(request, errorCode, "error " + errorCode);
      return;
    }
    switch (pickerPolicy) {
      case "ask":
        waiting.add(request);
        sink.event(promptEvent(request, "waiting", null));
        request.screen = sink.showScreen(request.id);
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
    if (request.consentFor != null && !(answer instanceof Number)) {
      if ("cancel".equals(answer) || "deny".equals(answer) || Boolean.FALSE.equals(answer)) {
        finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
      } else if ("continue".equals(answer)
          || "allow".equals(answer)
          || "account".equals(answer)
          || Boolean.TRUE.equals(answer)) {
        if (!consentAccountIsCurrent(request)) {
          finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
          throw new IllegalArgumentException(
              "the account asking for consent, "
                  + request.consentFor.optString("email")
                  + ", is no longer on the device: the sign-in was cancelled");
        }
        appSignIn();
        finish(request, 0, "account");
      } else {
        waiting.add(0, request);
        throw new IllegalArgumentException(
            "Google sign-in is asking for consent: answer continue or cancel, not " + answer);
      }
      return new JSONObject().put("requestId", request.id).put("answer", answer);
    }
    if (answer instanceof Number) {
      finish(request, ((Number) answer).intValue(), "error " + answer);
    } else if ("cancel".equals(answer)) {
      finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
    } else if ("account".equals(answer) || "pick".equals(answer)) {
      JSONObject account = new JSONObject(c.toString());
      for (String key : new String[] {"answer", "requestId", "id", "cmd", "full"}) {
        account.remove(key);
      }
      if (account.has("email") && !hasAccount(account.getString("email"))) {
        addAccount(accountFields(account));
      }
      if (!signedIn) {
        waiting.add(0, request);
        throw new IllegalArgumentException(
            "the device has no Google account to pick: answer with an email to add one");
      }
      if (account.has("email")) selectAccount(account.getString("email"));
      if (needsConsent(request, c.optBoolean("consent", false))) {
        return new JSONObject()
            .put("requestId", request.id)
            .put("answer", answer)
            .put("step", "consent");
      }
      appSignIn();
      finish(request, 0, "account");
    } else {
      waiting.add(0, request);
      throw new IllegalArgumentException(
          "auth answer must be account, cancel or a status code, not " + answer);
    }
    return new JSONObject().put("requestId", request.id).put("answer", answer);
  }

  private PickerRequest takeWaiting(int requestId) {
    for (java.util.Iterator<PickerRequest> it = waiting.iterator(); it.hasNext(); ) {
      PickerRequest r = it.next();
      if (r.id == requestId) {
        it.remove();
        return r;
      }
    }
    return null;
  }

  /**
   * The current account was picked for [request]: an account that has not signed in to this app
   * before asks for consent first, as Google does on a first sign-in, unless [given] already. The
   * request then waits again, on its consent step; returns whether it does.
   */
  private boolean needsConsent(PickerRequest request, boolean given) throws JSONException {
    if (authorized || given) return false;
    request.consentFor =
        new JSONObject().put("email", email).put("displayName", displayName).put("userId", userId);
    waiting.add(0, request);
    request.sink.event(promptEvent(request, "waiting", null));
    if (request.screen != null) request.screen.showConsent(request.consentFor);
    return true;
  }

  /**
   * Makes the account [request]'s consent step shows the current one again, as it is the one the
   * person agreed for even if another was selected meanwhile; false when it has left the device.
   */
  private boolean consentAccountIsCurrent(PickerRequest request) {
    String address = request.consentFor.optString("email");
    if (!hasAccount(address)) return false;
    try {
      selectAccount(address);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return true;
  }

  /** The person tapped [address] on the picker screen for [requestId]. */
  synchronized void pickOnScreen(int requestId, String address) {
    PickerRequest request = takeWaiting(requestId);
    if (request == null) return;
    if (!hasAccount(address)) {
      // Removed while the chooser still showed it: backs out, as the chooser would.
      finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
      return;
    }
    try {
      selectAccount(address);
      if (needsConsent(request, false)) return;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    appSignIn();
    finish(request, 0, "account");
  }

  /** The person answered the consent step on screen for [requestId]: Continue, or Cancel. */
  synchronized void consentOnScreen(int requestId, boolean allow) {
    PickerRequest request = takeWaiting(requestId);
    if (request == null) return;
    if (allow && consentAccountIsCurrent(request)) {
      appSignIn();
      finish(request, 0, "account");
    } else {
      finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
    }
  }

  /** The person backed out of the picker screen for [requestId]. */
  synchronized void cancelOnScreen(int requestId) {
    PickerRequest request = takeWaiting(requestId);
    if (request != null) finish(request, STATUS_SIGN_IN_CANCELLED, "cancel");
  }

  private void finish(PickerRequest request, int status, String answer) {
    // The account picked consents to the resolution's scopes, on screen or not, whichever is
    // current when the app reads the result.
    if (status == 0 && request.grantRequest > 0) consentedBy(request.grantRequest);
    if (request.screen != null) {
      request.screen.complete(status);
    } else {
      request.sink.deliver(request.requester, request.requestCode, status);
    }
    request.sink.event(promptEvent(request, "answered", answer));
  }

  private JSONObject promptEvent(PickerRequest request, String state, String answer) {
    try {
      JSONObject event =
          new JSONObject()
              .put("kind", "googleSignIn")
              .put("requestId", request.id)
              .put("state", state)
              .put("step", request.consentFor == null ? "chooseAccount" : "consent")
              .put("accounts", accountsJson());
      if (request.consentFor != null) {
        event.put("account", request.consentFor);
        event.put("shares", new JSONArray(java.util.Arrays.asList(CONSENT_SHARES)));
      }
      if (answer != null) event.put("answer", answer);
      return event;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The device's accounts, the current one first, as the picker lists them. */
  synchronized JSONArray accountsJson() throws JSONException {
    JSONArray accounts = new JSONArray();
    if (!signedIn) return accounts;
    accounts.put(
        new JSONObject()
            .put("email", email)
            .put("displayName", displayName)
            .put("userId", userId)
            .put("authorized", authorized)
            .put("current", true));
    for (JSONObject other : others) {
      accounts.put(
          new JSONObject()
              .put("email", other.optString("email"))
              .put("displayName", other.optString("displayName"))
              .put("userId", other.optString("userId"))
              .put("authorized", other.optBoolean("authorized", false))
              .put("current", false));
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
              .put("step", request.consentFor == null ? "chooseAccount" : "consent")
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
    if (active) {
      smsMode = "retriever";
      consentSender = null;
      scheduleSmsTimeout();
    }
  }

  /**
   * After {@link #SMS_TIMEOUT_MS} with no message matched, Play services ends the listen with
   * {@code SMS_RETRIEVED_ACTION}, status {@code TIMEOUT} and an empty message, as an emulator does
   * five minutes after {@code startSmsRetriever}. On the main looper, so the simulator's clock
   * (and {@code clock} advancing it) times it.
   */
  private void scheduleSmsTimeout() {
    long listen = smsListen.incrementAndGet();
    if (context == null) return;
    new android.os.Handler(android.os.Looper.getMainLooper())
        .postDelayed(
            () -> {
              if (smsListen.get() != listen || smsMode == null) return;
              smsMode = null;
              smsRetrieverActive = false;
              Intent intent = new Intent(ACTION_SMS_RETRIEVED);
              intent.putExtra(EXTRA_SMS_MESSAGE, "");
              try {
                Object st = GmsAuthTasks.status(context.getClassLoader(), STATUS_TIMEOUT, "Timeout");
                if (st instanceof Parcelable) intent.putExtra(EXTRA_STATUS, (Parcelable) st);
              } catch (ReflectiveOperationException | RuntimeException ignored) {
                // No Status class: the extra is left out.
              }
              sendAsPlayServices(intent);
            },
            SMS_TIMEOUT_MS);
  }

  /** {@code startSmsUserConsent(sender)}: the next message with a code from [sender] (any: null). */
  public void startSmsUserConsent(String sender) {
    this.smsRetrieverActive = true;
    smsMode = "consent";
    consentSender = sender == null || sender.isEmpty() ? null : sender;
    scheduleSmsTimeout();
  }

  /**
   * An incoming message, as Play services hears it (SmsMessages): for the SMS Retriever, a message
   * holding the app's 11-character hash is broadcast to it in full ({@code SMS_RETRIEVED_ACTION},
   * status SUCCESS); for User Consent, a message from the sender (any, when none was given) with a
   * one-time code (4 to 10 letters and digits, a digit among them) is broadcast with the consent
   * intent and no message. Either listens once, as on a device. Returns what it did, or null.
   */
  public String onIncomingSms(String from, String body) {
    String mode = smsMode;
    if (mode == null || body == null) return null;
    if (mode.equals("retriever")) {
      String hash = appHash();
      if (hash == null || !body.contains(hash)) return null;
      smsMode = null;
      smsRetrieverActive = false;
      smsListen.incrementAndGet();
      injectSms(body, null);
      return "smsRetriever";
    }
    String sender = consentSender;
    if (sender != null && !sender.equals(from)) return null;
    if (!java.util.regex.Pattern.compile("(?<![A-Za-z0-9])(?=[A-Za-z0-9]*[0-9])[A-Za-z0-9]{4,10}(?![A-Za-z0-9])")
        .matcher(body)
        .find()) {
      return null;
    }
    smsMode = null;
    smsRetrieverActive = false;
    smsListen.incrementAndGet();
    lastSmsMessage = body;
    if (context == null) return "smsUserConsent";
    main.execute(
        () -> {
          Intent intent = new Intent(ACTION_SMS_RETRIEVED);
          Intent consent =
              new Intent(ACTION_SMS_CONSENT)
                  .setPackage("com.google.android.gms")
                  .putExtra(EXTRA_SMS_MESSAGE, body)
                  .putExtra("sender", from);
          intent.putExtra(EXTRA_CONSENT_INTENT, consent);
          try {
            Object st = GmsAuthTasks.status(context.getClassLoader(), 0, "OK");
            if (st instanceof Parcelable) intent.putExtra(EXTRA_STATUS, (Parcelable) st);
          } catch (ReflectiveOperationException | RuntimeException ignored) {
            // No Status class: the extra is left out.
          }
          sendAsPlayServices(intent);
        });
    return "smsUserConsent";
  }

  /**
   * The app's SMS Retriever hash, as Google's AppSignatureHelper computes it: the first 9 bytes of
   * SHA-256 over "package signature" (the signing certificate as hex), base64, 11 characters.
   */
  String appHash() {
    if (context == null) return null;
    try {
      android.content.pm.PackageInfo info =
          context
              .getPackageManager()
              .getPackageInfo(context.getPackageName(), android.content.pm.PackageManager.GET_SIGNATURES);
      if (info.signatures == null || info.signatures.length == 0) return null;
      String appInfo = context.getPackageName() + " " + info.signatures[0].toCharsString();
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(appInfo.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      byte[] nine = java.util.Arrays.copyOf(digest, 9);
      return java.util.Base64.getEncoder().encodeToString(nine).substring(0, 11);
    } catch (Exception e) {
      return null;
    }
  }

  /** Broadcasts {@code SMS_RETRIEVED_ACTION} with the given OTP/SMS message. */
  public void injectSms(String message, ClassLoader loader) {
    this.lastSmsMessage = message;
    // The message completes the listen, as one heard from SmsMessages does: no later TIMEOUT.
    smsMode = null;
    smsRetrieverActive = false;
    smsListen.incrementAndGet();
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
          sendAsPlayServices(intent);
        });
  }

  /** {@code SmsRetriever.SEND_PERMISSION}, which apps register their SMS receiver with. */
  static final String SMS_SEND_PERMISSION = "com.google.android.gms.auth.api.phone.permission.SEND";

  /**
   * Broadcasts [intent] as Play services, which holds {@link #SMS_SEND_PERMISSION}: a receiver the
   * app registered with that permission (as the SMS Retriever guide asks) hears it. The sender here
   * is the app's own context, so it holds the permission for the send alone.
   */
  private void sendAsPlayServices(Intent intent) {
    android.app.Application application = (android.app.Application) context.getApplicationContext();
    org.robolectric.shadows.ShadowApplication shadow = org.robolectric.Shadows.shadowOf(application);
    boolean had = context.checkSelfPermission(SMS_SEND_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    if (!had) shadow.grantPermissions(SMS_SEND_PERMISSION);
    try {
      context.sendBroadcast(intent);
    } finally {
      if (!had) shadow.denyPermissions(SMS_SEND_PERMISSION);
    }
  }

  // ---- Reflection builders for GMS Auth / Identity types ----

  /** Constructs a {@code com.google.android.gms.auth.api.signin.GoogleSignInAccount}. */
  Object buildGoogleSignInAccount(ClassLoader loader) {
    if (!signedIn) return null;
    try {
      return buildGoogleSignInAccount(loader, currentAccount(), idToken());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A {@code GoogleSignInAccount} for [account], one of the device's, with [token]. */
  private Object buildGoogleSignInAccount(ClassLoader loader, JSONObject account, String token) {
    try {
      String json = accountJson(account, token).toString();
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.auth.api.signin.GoogleSignInAccount", false, loader);
      // Preferred: GoogleSignInAccount.zaa / fromJsonString(String)
      try {
        Method fromJson = cls.getDeclaredMethod("zab", String.class);
        fromJson.setAccessible(true);
        return fromJson.invoke(null, json);
      } catch (NoSuchMethodException ignored) {
      }
      try {
        Method fromJson = cls.getMethod("fromJsonString", String.class);
        return fromJson.invoke(null, json);
      } catch (NoSuchMethodException ignored) {
      }
      // Fallback: test mirror constructor(id, email, displayName, idToken)
      for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
        if (ctor.getParameterCount() == 4) {
          ctor.setAccessible(true);
          return ctor.newInstance(
              account.getString("userId"),
              account.getString("email"),
              account.optString("displayName"),
              token);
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

  /** An emulator's SIM number, which the hint offers when {@code telephony} set none. */
  static final String EMULATOR_PHONE_NUMBER = "+15551234567";

  /**
   * The device's line 1 number in E.164, for the phone number hint: {@code telephony}'s
   * {@code phoneNumber}, else an emulator's SIM number, as the emulator's hint offers it.
   */
  private String devicePhoneNumber() {
    String number =
        context == null
            ? null
            : ee.schimke.composeai.simulator.shadows.SimulatorShadowTelephonyManager
                .deviceLine1Number(context);
    if (number == null || number.trim().isEmpty()) return EMULATOR_PHONE_NUMBER;
    String digits = number.replaceAll("[^0-9]", "");
    if (digits.isEmpty()) return null;
    if (number.trim().startsWith("+")) return "+" + digits;
    // A national number, as an emulator's 5551234567: the US, as the emulator's SIM is.
    return digits.length() == 10 ? "+1" + digits : "+" + digits;
  }

  /**
   * {@code AuthorizationClient.authorize}: whether the app already has [requested] (its consent
   * given before), so the result carries the token with no resolution. The first request for a
   * scope instead resolves through Play services' "Choose an account" screen, as on a device.
   */
  synchronized boolean hasGrant(List<String> requested) {
    java.util.Set<String> mine = grants.get(userId);
    return signedIn && (requested.isEmpty() || (mine != null && mine.containsAll(requested)));
  }

  /**
   * The consent screen for [requested] is about to show: its request id, which the resolution's
   * intent and the picker's result carry, so each resolution grants its own scopes.
   */
  synchronized int awaitGrant(List<String> requested) {
    int id = nextGrantRequest++;
    pendingGrants.put(id, List.copyOf(requested));
    return id;
  }

  /**
   * Resolution [requestId] ended with [status]: 0 grants its scopes to the account picked (the
   * current one by then).
   */
  synchronized String finishGrant(int status, int requestId) {
    List<String> scopes = pendingGrants.remove(requestId);
    String user = grantUsers.remove(requestId);
    if (status == 0 && scopes != null) {
      grants
          .computeIfAbsent(user != null ? user : userId, k -> new java.util.LinkedHashSet<>())
          .addAll(scopes);
    }
    return user;
  }

  /** The picker completed resolution [requestId] with the account now current. */
  synchronized void consentedBy(int requestId) {
    if (pendingGrants.containsKey(requestId)) grantUsers.put(requestId, userId);
  }

  /** The newest resolution still waiting, or -1: for tests. */
  synchronized int lastPendingGrant() {
    return pendingGrants.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
  }

  /** An {@code AuthorizationResult} that needs the app to start [resolution] first. */
  Object buildAuthorizationResolution(ClassLoader loader, PendingIntent resolution) {
    try {
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.auth.api.identity.AuthorizationResult", false, loader);
      for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
        Class<?>[] p = ctor.getParameterTypes();
        if (p.length == 6 && p[0] == String.class && p[5] == PendingIntent.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(null, null, null, List.of(), null, resolution);
        }
      }
    } catch (ReflectiveOperationException e) {
      unbuilt("AuthorizationResult", e);
    }
    unbuilt("AuthorizationResult", null);
    return null;
  }

  /** Constructs a {@code com.google.android.gms.auth.api.identity.AuthorizationResult}. */
  Object buildAuthorizationResult(ClassLoader loader) {
    return buildAuthorizationResult(loader, null);
  }

  /**
   * The {@code AuthorizationResult} for the account with [consentingUser] (the current account when
   * null or gone): a resolution's result is the account that consented, whichever is current when
   * the app reads it.
   */
  synchronized Object buildAuthorizationResult(ClassLoader loader, String consentingUser) {
    JSONObject other = null;
    if (consentingUser != null && !(signedIn && consentingUser.equals(userId))) {
      for (JSONObject candidate : others) {
        if (consentingUser.equals(candidate.optString("userId"))) other = candidate;
      }
    }
    try {
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.auth.api.identity.AuthorizationResult", false, loader);
      String idTokenFor =
          other == null
              ? idToken()
              : unsignedToken(
                  other.optString("userId"), other.optString("email"), other.optString("displayName"));
      Object account =
          other == null
              ? buildGoogleSignInAccount(loader)
              : buildGoogleSignInAccount(loader, other, idTokenFor);
      for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
        Class<?>[] p = ctor.getParameterTypes();
        if (p.length == 6 && p[0] == String.class && p[1] == String.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(
              serverAuthCode,
              accessToken,
              idTokenFor,
              scopes,
              account,
              null);
        }
        if (p.length == 3 && p[0] == String.class && p[1] == String.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(serverAuthCode, accessToken, idTokenFor);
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
    return accountJson(currentAccount(), idToken());
  }

  private JSONObject accountJson(JSONObject account, String token) throws JSONException {
    JSONObject json = new JSONObject();
    json.put("id", account.getString("userId"));
    json.put("tokenId", token);
    json.put("email", account.getString("email"));
    json.put("displayName", account.optString("displayName"));
    json.put("givenName", account.optString("givenName"));
    json.put("familyName", account.optString("familyName"));
    json.put("expirationTime", System.currentTimeMillis() / 1000L + 3600L);
    json.put("obfuscatedIdentifier", account.getString("userId"));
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
        clearAppSignIn();
        signedIn = false;
        authorized = false;
        synchronized (this) {
          grants.clear();
          // Consented resolutions not yet read fail rather than undo the sign-out.
          voidResolutionsOf(java.util.Set.of(), true);
        }
        others.clear();
        break;
      case "addAccount":
        addAccount(accountFields(c));
        break;
      case "removeAccount":
        removeAccount(c.getString("email"));
        break;
      case "selectAccount":
        selectAccount(c.getString("email"));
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
            "auth action must be signIn, signOut, appSignOut, addAccount, removeAccount, selectAccount,"
                + " sms, clear or empty, not '" + action + "'");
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
    if (signedIn) out.put("accounts", accountsJson());
    JSONObject app = appAccount();
    out.put("appSignedIn", app != null);
    if (app != null) out.put("appAccount", app.optString("email"));
    out.put("picker", pickerPolicy);
    out.put("phoneHint", phoneHintAnswer);
    synchronized (this) {
      java.util.Set<String> mine = grants.get(userId);
      out.put("grantedScopes", new JSONArray(mine == null ? List.of() : mine));
    }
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
