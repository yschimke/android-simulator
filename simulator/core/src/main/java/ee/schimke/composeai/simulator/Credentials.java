package ee.schimke.composeai.simulator;

import android.credentials.ClearCredentialStateException;
import android.credentials.ClearCredentialStateRequest;
import android.credentials.CreateCredentialException;
import android.credentials.CreateCredentialRequest;
import android.credentials.CreateCredentialResponse;
import android.credentials.Credential;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.os.Bundle;
import android.os.OutcomeReceiver;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The platform's Credential Manager (API 34+), which androidx.credentials calls on those levels,
 * answered in place of the system's account sheet. Robolectric's {@code CredentialManager} has no
 * service behind it: {@code getCredential} and {@code createCredential} never called back, and a
 * sign-in screen waited for good. {@link SimulatorShadowCredentialManager} routes both here.
 *
 * <p>Under the {@code auto} policy (the default) a saved password is returned to a request that
 * asks for passwords, as one-tap sign-in returns the only account, and anything else is {@code
 * TYPE_NO_CREDENTIAL}; a password the app saves ({@code CreatePasswordRequest}) is kept for the
 * next request, and any other credential it creates (a passkey) is cancelled, there being no
 * provider to hold it. Under {@code cancel} every request is {@code TYPE_USER_CANCELED}; under
 * {@code ask} each is a {@code credentials} event that waits for the {@code credentials} command's
 * answer: a {@code password} ({@code {"id","password"}}), any {@code credential} ({@code
 * {"type","data"}}, the data a provider would return, e.g. a passkey's {@code
 * androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON}), {@code none} or {@code cancel}.
 *
 * <p>With the simulated Play services, passkeys go to Google Password Manager ({@link Passkeys}),
 * as on a phone with Play services 26.48.32 (checked on an emulator): a create shows GPM's sheet,
 * checks the {@code rp.id}'s Digital Asset Links, asks for the screen lock and saves the key; a get
 * offers the {@code rpId}'s passkeys (and saved passwords) and asks for the screen lock before it
 * signs. Each sheet is a {@code credentials} event naming it ({@code sheet}); under {@code auto} it
 * continues with the first entry and the screen lock succeeds, as a person tapping through; under
 * {@code ask} it waits for {@code answer} ({@code continue}, a {@code credentialId}, a password,
 * or {@code cancel}) and the screen lock is a {@code prompt} the {@code biometric} policy answers.
 */
public final class Credentials {

  static final String PASSWORD = "android.credentials.TYPE_PASSWORD_CREDENTIAL";
  static final String KEY_ID = "androidx.credentials.BUNDLE_KEY_ID";
  static final String KEY_PASSWORD = "androidx.credentials.BUNDLE_KEY_PASSWORD";

  /** Google ID tokens' type: {@code GetGoogleIdOption} and {@code GetSignInWithGoogleOption}. */
  public static final String GOOGLE_ID =
      "com.google.android.libraries.identity.googleid.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL";

  /**
   * The device's Google account, as Play services' Credential Manager provider offers it for
   * Sign in with Google. Installed by the simulated Play services Auth ({@code GmsAuth}).
   */
  public interface GoogleAccounts {
    /**
     * The credential data a {@code GoogleIdTokenCredential} is read from for a request with
     * [optionData] (its server client id, nonce, {@code filterByAuthorizedAccounts}), or null
     * when there is no account to offer (signed out, or none has authorized this app yet).
     */
    Bundle credential(Bundle optionData);

    /** Who [credential] (from {@link #credential}) is, for the event. */
    String describe(Bundle credential);

    /** The device's signed-in Google account's email, or null when signed out. */
    default String account() {
      return null;
    }

    /**
     * Why the option [optionData] got no credential when the account is signed in: {@code reauth}
     * (Sign in with Google, an unregistered server client: the account chooser, then "[16] Account
     * reauth failed."), {@code unregistered}, or null.
     */
    default String refusal(Bundle optionData) {
      return null;
    }
  }

  public static volatile GoogleAccounts googleAccounts;

  /** A passkey's credential type, as androidx.credentials sends it to the platform. */
  public static final String PUBLIC_KEY = "androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL";

  static final String KEY_REQUEST_JSON = "androidx.credentials.BUNDLE_KEY_REQUEST_JSON";
  static final String KEY_REGISTRATION_RESPONSE =
      "androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON";
  static final String KEY_AUTHENTICATION_RESPONSE =
      "androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON";

  /** androidx.credentials' {@code CreatePublicKeyCredentialDomException} type, before its error. */
  static final String CREATE_DOM =
      "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.";

  /** androidx.credentials' {@code GetPublicKeyCredentialDomException} type, before its error. */
  static final String GET_DOM =
      "androidx.credentials.TYPE_GET_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.";

  /**
   * Google Password Manager's passkeys, installed by the simulated Play services: the WebAuthn side
   * of a passkey create or get. The sheets, the screen lock and the errors are this class's.
   */
  public interface Passkeys {
    /** The Google account passkeys are saved to, for the sheets; null for none. */
    String account();

    /**
     * Null when the app [pkg] may use [rpId]'s credentials (its Digital Asset Links name the app);
     * else why not. May fetch {@code assetlinks.json}: never called on the main thread.
     */
    String verify(String pkg, String rpId);

    /** Whether a passkey the create request's {@code excludeCredentials} names is saved. */
    boolean excluded(String requestJson);

    /** Saves a passkey for the create request [requestJson] by [pkg]: the registration JSON. */
    String register(String pkg, String requestJson) throws Exception;

    /**
     * The saved passkeys the get request [requestJson] may use, each {@code {credentialId,
     * userName, displayName}}.
     */
    JSONArray candidates(String requestJson) throws JSONException;

    /** An assertion of the passkey [credentialId] for the get request [requestJson] by [pkg]. */
    String assertion(String pkg, String credentialId, String requestJson) throws Exception;

    /**
     * What Google Password Manager is set to fail a create with: {@code timeout} (its "[15] Flow
     * has timed out.", once), {@code locked} (the account's passkeys aren't unlocked on this
     * device, until reset), or null.
     */
    default String failure() {
      return null;
    }

    /** "Reset passkeys": deletes the account's passkeys, which unlocks it. */
    default void reset() {}

    /** Whether a phone is nearby to scan the QR code of "Use another device" (hybrid). */
    default boolean otherDevice() {
      return false;
    }

    /** The nearby phone's passkeys the get request may use, as {@link #candidates}. */
    default JSONArray otherDeviceCandidates(String requestJson) throws JSONException {
      return new JSONArray();
    }

    /** Whether a passkey the create request's {@code excludeCredentials} names is on the nearby phone. */
    default boolean otherDeviceExcluded(String requestJson) {
      return false;
    }

    /** Saves a passkey on the nearby phone, through the QR code: the registration JSON. */
    default String registerOnOtherDevice(String pkg, String requestJson) throws Exception {
      throw new IllegalStateException("no other device");
    }

    /** An assertion of the nearby phone's passkey [credentialId], through the QR code. */
    default String otherDeviceAssertion(String pkg, String credentialId, String requestJson)
        throws Exception {
      throw new IllegalStateException("no other device");
    }
  }

  /** GPM's failure for a create that ran out of time. */
  static final String GPM = "Google Password Manager";

  static final String TIMED_OUT = "[15] Flow has timed out.";
  static final String NOT_ALLOWED = "User canceled the request";

  public static volatile Passkeys passkeys;

  /**
   * Starts another app's PendingIntent activity for a result, as the system starts a credential
   * provider's chosen entry: installed by the device's apps ({@code DeviceApps}), absent when this
   * app is alone on its device.
   */
  public interface ProviderUi {
    void startForResult(
        android.app.PendingIntent pending,
        android.content.Intent fillIn,
        java.util.function.BiConsumer<Integer, android.content.Intent> done);
  }

  public static volatile ProviderUi providerUi;

  private static String policy = "auto";

  /** Saved passwords: id → password. */
  private static final Map<String, String> passwords = new LinkedHashMap<>();

  private static final List<Request> waiting = new ArrayList<>();
  private static int nextId = 1;
  static volatile Protocol protocol;

  private static final class Request {
    final int id;
    final GetCredentialRequest get;
    final CreateCredentialRequest create;
    final Executor executor;
    final Object callback;
    /** The sheet shown for it, for the event and an {@code ask} answer; null for none. */
    JSONObject sheet;
    /** A passkey request's JSON. */
    String requestJson;
    /** The app cancelled it: the flow stops, and no answer reaches its callback. */
    volatile boolean withdrawn;
    /** Withdraws the screen-lock prompt shown for it, while one waits. */
    Runnable dismissPrompt;
    /** A get's passkey options' request JSONs, in order; a passkey entry names its option. */
    List<String> options = new ArrayList<>();
    /** The options whose rpId's asset links name the app: the only ones the QR code may answer. */
    List<String> verifiedOptions = new ArrayList<>();
    /** A create's asset-links result, once checked: null not yet, "" verified, else why not. */
    String createProblem;
    /** The third-party providers' entries on its sheet, in the order an answer's index names. */
    List<CredentialProviders.Entry> providerEntries = new ArrayList<>();
    /** Google Password Manager's passkeys found for a get, kept for a sheet shown again. */
    JSONArray gpmKeys = new JSONArray();

    Request(GetCredentialRequest get, CreateCredentialRequest create, Executor executor, Object callback) {
      this.id = nextId++;
      this.get = get;
      this.create = create;
      this.executor = executor;
      this.callback = callback;
    }
  }

  public static synchronized void get(
      GetCredentialRequest request,
      android.os.CancellationSignal signal,
      Executor executor,
      OutcomeReceiver<GetCredentialResponse, GetCredentialException> callback) {
    Request pending = new Request(request, null, executor, callback);
    withdrawOnCancel(pending, signal);
    switch (policy) {
      case "cancel":
        failGet(pending, GetCredentialException.TYPE_USER_CANCELED, "cancelled");
        break;
      case "ask":
        if (viaSheet(request)) {
          offerPasskeys(pending);
          break;
        }
        waiting.add(pending);
        event(pending, "waiting", null);
        break;
      default:
        Bundle google;
        if (viaSheet(request)) {
          offerPasskeys(pending);
          break;
        }
        if (asksFor(request, PASSWORD) && !passwords.isEmpty()) {
          Map.Entry<String, String> first = passwords.entrySet().iterator().next();
          answerPassword(pending, first.getKey(), first.getValue());
        } else if ((google = google(request)) != null) {
          answerGoogle(pending, google);
        } else {
          failWithoutCredential(pending);
        }
    }
  }

  public static synchronized void create(
      CreateCredentialRequest request,
      android.os.CancellationSignal signal,
      Executor executor,
      OutcomeReceiver<CreateCredentialResponse, CreateCredentialException> callback) {
    Request pending = new Request(null, request, executor, callback);
    withdrawOnCancel(pending, signal);
    boolean passkey = PUBLIC_KEY.equals(request.getType()) && passkeys != null;
    if (passkey) {
      pending.requestJson = request.getCredentialData().getString(KEY_REQUEST_JSON);
      pending.sheet =
          passkeys.account() == null
              ? anotherDeviceCreateSheet(pending.requestJson)
              : createSheet(pending.requestJson);
    }
    switch (policy) {
      case "ask":
        if (PUBLIC_KEY.equals(request.getType())
            && passkeys == null
            && !CredentialProviders.enabled(app()).isEmpty()) {
          pending.requestJson = request.getCredentialData().getString(KEY_REQUEST_JSON);
          saveTo(pending, false);
          break;
        }
        waiting.add(pending);
        event(pending, "waiting", null);
        break;
      case "auto":
        if (PASSWORD.equals(request.getType())) {
          savePassword(pending);
          break;
        }
        if (PUBLIC_KEY.equals(request.getType())
            && passkeys == null
            && !CredentialProviders.enabled(app()).isEmpty()) {
          saveTo(pending, true);
          break;
        }
        if (passkey) {
          event(pending, "answered", "continue");
          if ("createOnAnotherDevice".equals(pending.sheet.optString("sheet"))) {
            anotherDevice(pending, true);
          } else {
            createPasskey(pending, true);
          }
          break;
        }
        // Fall through: nothing holds a passkey without Play services.
      default:
        failCreate(pending, CreateCredentialException.TYPE_USER_CANCELED, "cancelled");
    }
  }

  /** Requests prepared with {@code prepareGetCredential}, by their pending handle. */
  private static final Map<Object, GetCredentialRequest> prepared =
      java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

  static final String QUERY_PERMISSION =
      "android.permission.CREDENTIAL_MANAGER_QUERY_CANDIDATE_CREDENTIALS";

  /**
   * {@code prepareGetCredential}: a framework {@code PrepareGetCredentialResponse} whose queries
   * ({@code hasCredentialResults} and the rest) the framework's own code refuses with "caller
   * doesn't have the permission to query credential results", as on a device for an app without
   * the privileged {@link #QUERY_PERMISSION}; its pending handle shows the request later.
   */
  public static void prepare(
      GetCredentialRequest request,
      android.os.CancellationSignal signal,
      Executor executor,
      OutcomeReceiver<android.credentials.PrepareGetCredentialResponse, GetCredentialException>
          callback) {
    if (signal != null && signal.isCanceled()) return;
    try {
      boolean permitted =
          app().checkSelfPermission(QUERY_PERMISSION)
              == android.content.pm.PackageManager.PERMISSION_GRANTED;
      Class<?> internalType = Class.forName("android.credentials.PrepareGetCredentialResponseInternal");
      Object internal =
          internalType
              .getConstructor(
                  boolean.class,
                  java.util.Set.class,
                  boolean.class,
                  boolean.class,
                  android.app.PendingIntent.class)
              .newInstance(permitted, new java.util.HashSet<String>(), false, false, null);
      Class<?> transport =
          Class.forName("android.credentials.CredentialManager$GetCredentialTransportPendingUseCase");
      java.lang.reflect.Constructor<android.credentials.PrepareGetCredentialResponse> constructor =
          android.credentials.PrepareGetCredentialResponse.class.getDeclaredConstructor(
              internalType, transport);
      constructor.setAccessible(true);
      android.credentials.PrepareGetCredentialResponse response =
          constructor.newInstance(internal, null);
      prepared.put(response.getPendingGetCredentialHandle(), request);
      executor.execute(() -> callback.onResult(response));
    } catch (ReflectiveOperationException | RuntimeException e) {
      GetCredentialException error =
          new GetCredentialException(GetCredentialException.TYPE_UNKNOWN, String.valueOf(e));
      executor.execute(() -> callback.onError(error));
    }
  }

  /** {@code getCredential} with a prepared request's pending handle: that request, now. */
  public static void getPrepared(
      Object handle,
      android.os.CancellationSignal signal,
      Executor executor,
      OutcomeReceiver<GetCredentialResponse, GetCredentialException> callback) {
    GetCredentialRequest request = prepared.get(handle);
    if (request == null) {
      GetCredentialException error =
          new GetCredentialException(
              GetCredentialException.TYPE_UNKNOWN, "the pending handle was not prepared here");
      executor.execute(() -> callback.onError(error));
      return;
    }
    get(request, signal, executor, callback);
  }

  /**
   * Answers {@code CredentialManager.clearCredentialState}: tells the app the active credential
   * session state is cleared, without showing UI or hanging on Robolectric's absent service.
   */
  public static synchronized void clear(
      ClearCredentialStateRequest request,
      android.os.CancellationSignal signal,
      Executor executor,
      OutcomeReceiver<Void, ClearCredentialStateException> callback) {
    if (signal != null && signal.isCanceled()) return;
    List<android.content.ComponentName> providers = CredentialProviders.enabled(app());
    if (!providers.isEmpty()) {
      // Each enabled provider hears of it first, as the system tells them before it answers.
      CredentialProviders.clear(
          app(),
          request,
          () -> {
            Protocol sink = protocol;
            if (signal != null && signal.isCanceled()) {
              // The app gave up while the providers were clearing: no answer, as for get and
              // create.
              if (sink != null) {
                sink.event(
                    "credentials",
                    new Protocol.Json().put("op", "clear").put("state", "cancelled").object());
              }
              return;
            }
            executor.execute(() -> callback.onResult(null));
            if (sink != null) {
              sink.event(
                  "credentials",
                  new Protocol.Json()
                      .put("op", "clear")
                      .put("state", "cleared")
                      .put("providers", providers.size())
                      .object());
            }
          });
      return;
    }
    executor.execute(() -> callback.onResult(null));
    Protocol sink = protocol;
    if (sink != null) {
      sink.event(
          "credentials",
          new Protocol.Json().put("op", "clear").put("state", "cleared").object());
    }
  }

  /**
   * The app cancelled [pending] (its {@code CancellationSignal}): a waiting request is withdrawn,
   * so no later answer reaches its callback, as the system's sheet goes away.
   */
  private static void withdrawOnCancel(Request pending, android.os.CancellationSignal signal) {
    if (signal == null) return;
    signal.setOnCancelListener(
        () -> {
          synchronized (Credentials.class) {
            pending.withdrawn = true;
            Runnable dismiss = pending.dismissPrompt;
            if (dismiss != null) dismiss.run();
            if (waiting.remove(pending)) event(pending, "cancelled", null);
          }
        });
  }

  /** The Google account's credential for the request's first Google ID option, if any. */
  private static Bundle google(GetCredentialRequest request) {
    GoogleAccounts accounts = googleAccounts;
    if (accounts == null) return null;
    for (CredentialOption option : request.getCredentialOptions()) {
      if (!GOOGLE_ID.equals(option.getType())) continue;
      Bundle data = accounts.credential(option.getCredentialRetrievalData());
      if (data != null) return data;
    }
    return null;
  }

  /**
   * Nothing to answer [pending] with: an unregistered Sign in with Google client fails as Play
   * services refuses it (the account chooser, then "[16] Account reauth failed."); a Google-only
   * request with Play services' wording, without the framework's period; anything else with the
   * framework's "No credentials available.".
   */
  private static void failWithoutCredential(Request pending) {
    GetCredentialRequest request = pending.get;
    if ("reauth".equals(googleRefusal(request))) {
      event(pending, "answered", "google reauth");
      failGet(pending, GetCredentialException.TYPE_USER_CANCELED, "[16] Account reauth failed.");
    } else if (asksFor(request, GOOGLE_ID) && !asksFor(request, PASSWORD)) {
      failGet(pending, GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available");
    } else {
      failGet(pending, GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available.");
    }
  }

  /** The first Google ID option's refusal ({@link GoogleAccounts#refusal}), or null. */
  private static String googleRefusal(GetCredentialRequest request) {
    GoogleAccounts accounts = googleAccounts;
    if (accounts == null) return null;
    for (CredentialOption option : request.getCredentialOptions()) {
      if (!GOOGLE_ID.equals(option.getType())) continue;
      String refusal = accounts.refusal(option.getCredentialRetrievalData());
      if (refusal != null) return refusal;
    }
    return null;
  }

  private static void answerGoogle(Request pending, Bundle data) {
    respondGet(pending, new GetCredentialResponse(new Credential(GOOGLE_ID, data)));
    GoogleAccounts accounts = googleAccounts;
    event(pending, "answered", "google " + (accounts == null ? "" : accounts.describe(data)));
  }

  private static boolean asksFor(GetCredentialRequest request, String type) {
    for (CredentialOption option : request.getCredentialOptions()) {
      if (type.equals(option.getType())) return true;
    }
    return false;
  }

  private static void savePassword(Request pending) {
    Bundle data = pending.create.getCredentialData();
    String id = data.getString(KEY_ID);
    passwords.remove(id);
    passwords.put(id, data.getString(KEY_PASSWORD));
    respondCreate(pending, new CreateCredentialResponse(new Bundle()));
    event(pending, "saved", id);
  }

  private static void answerPassword(Request pending, String id, String password) {
    Bundle data = new Bundle();
    data.putString(KEY_ID, id);
    data.putString(KEY_PASSWORD, password);
    respondGet(pending, new GetCredentialResponse(new Credential(PASSWORD, data)));
    event(pending, "answered", "password " + id);
  }

  @SuppressWarnings("unchecked")
  private static void respondGet(Request pending, GetCredentialResponse response) {
    OutcomeReceiver<GetCredentialResponse, GetCredentialException> callback =
        (OutcomeReceiver<GetCredentialResponse, GetCredentialException>) pending.callback;
    if (pending.withdrawn) return;
    pending.executor.execute(() -> callback.onResult(response));
  }

  @SuppressWarnings("unchecked")
  private static void failGet(Request pending, String type, String message) {
    OutcomeReceiver<GetCredentialResponse, GetCredentialException> callback =
        (OutcomeReceiver<GetCredentialResponse, GetCredentialException>) pending.callback;
    GetCredentialException error = new GetCredentialException(type, message);
    if (pending.withdrawn) return;
    pending.executor.execute(() -> callback.onError(error));
    event(pending, "answered", type);
  }

  @SuppressWarnings("unchecked")
  private static void respondCreate(Request pending, CreateCredentialResponse response) {
    OutcomeReceiver<CreateCredentialResponse, CreateCredentialException> callback =
        (OutcomeReceiver<CreateCredentialResponse, CreateCredentialException>) pending.callback;
    if (pending.withdrawn) return;
    pending.executor.execute(() -> callback.onResult(response));
  }

  @SuppressWarnings("unchecked")
  private static void failCreate(Request pending, String type, String message) {
    OutcomeReceiver<CreateCredentialResponse, CreateCredentialException> callback =
        (OutcomeReceiver<CreateCredentialResponse, CreateCredentialException>) pending.callback;
    CreateCredentialException error = new CreateCredentialException(type, message);
    if (pending.withdrawn) return;
    pending.executor.execute(() -> callback.onError(error));
    event(pending, "answered", type);
  }

  private static void event(Request pending, String state, String answer) {
    Protocol sink = protocol;
    if (sink == null) return;
    sink.event("credentials", describe(pending).put("state", state).put("answer", answer).object());
  }

  private static Protocol.Json describe(Request pending) {
    Protocol.Json json = new Protocol.Json().put("requestId", pending.id);
    if (pending.sheet != null) json.put("sheet", copy(pending.sheet));
    if (pending.get != null) {
      JSONArray types = new JSONArray();
      for (CredentialOption option : pending.get.getCredentialOptions()) types.put(option.getType());
      json.put("op", "get").put("types", types);
    } else {
      json.put("op", "create").put("type", pending.create.getType());
      String id = pending.create.getCredentialData().getString(KEY_ID);
      if (id != null) json.put("credentialId", id);
    }
    return json;
  }

  /** The {@code credentials} command. */
  static synchronized JSONObject command(JSONObject c) throws JSONException {
    if (c.has("policy")) {
      String value = c.getString("policy");
      if (!java.util.Arrays.asList("auto", "ask", "cancel").contains(value)) {
        throw new IllegalArgumentException("credentials policy is auto, ask or cancel, not " + value);
      }
      policy = value;
    }
    if (c.has("save")) {
      JSONObject save = c.getJSONObject("save");
      passwords.put(save.getString("id"), save.getString("password"));
    }
    if (c.optBoolean("forget", false)) passwords.clear();
    if (c.has("answer")) return answer(c);
    JSONArray pending = new JSONArray();
    for (Request request : waiting) pending.put(describe(request).object());
    return new Protocol.Json()
        .put("policy", policy)
        .put("passwords", new JSONArray(passwords.keySet()))
        .put("waiting", pending)
        .object();
  }

  private static JSONObject answer(JSONObject c) throws JSONException {
    Object which = c.opt("requestId");
    int id = which instanceof Number ? ((Number) which).intValue() : -1;
    Request pending = null;
    for (Request request : waiting) {
      if (id < 0 || request.id == id) {
        pending = request;
        break;
      }
    }
    if (pending == null) throw new IllegalArgumentException("no credential request is waiting");
    Object answer = c.get("answer");
    if (pending.sheet != null && answerSheet(pending, answer, c)) {
      return describe(pending).put("answered", true).object();
    }
    if ("cancel".equals(answer)) {
      waiting.remove(pending);
      if (pending.get != null) failGet(pending, GetCredentialException.TYPE_USER_CANCELED, "cancelled");
      else failCreate(pending, CreateCredentialException.TYPE_USER_CANCELED, "cancelled");
    } else if ("google".equals(answer) && pending.get != null) {
      Bundle google = google(pending.get);
      String refusal = google == null ? googleRefusal(pending.get) : null;
      if (refusal != null) {
        // An unregistered server client id: Play services refuses it, as the automatic path does.
        waiting.remove(pending);
        if ("reauth".equals(refusal)) {
          event(pending, "answered", "google reauth");
          failGet(pending, GetCredentialException.TYPE_USER_CANCELED, "[16] Account reauth failed.");
        } else {
          event(pending, "answered", "google " + refusal);
          failGet(pending, GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available");
        }
        return describe(pending).put("answered", true).object();
      }
      if (google == null) {
        throw new IllegalArgumentException(
            "no Google account to answer with: sign one in with {\"cmd\":\"auth\",\"action\":\"signIn\"}");
      }
      waiting.remove(pending);
      answerGoogle(pending, google);
    } else if ("none".equals(answer)) {
      waiting.remove(pending);
      if (pending.get != null) failGet(pending, GetCredentialException.TYPE_NO_CREDENTIAL, "none");
      else failCreate(pending, CreateCredentialException.TYPE_NO_CREATE_OPTIONS, "none");
    } else if ("save".equals(answer) && pending.create != null) {
      waiting.remove(pending);
      if (PASSWORD.equals(pending.create.getType())) {
        savePassword(pending);
      } else {
        respondCreate(pending, new CreateCredentialResponse(bundle(c.optJSONObject("data"))));
        event(pending, "answered", pending.create.getType());
      }
    } else if (answer instanceof JSONObject && pending.get != null) {
      JSONObject object = (JSONObject) answer;
      if (object.has("password")) {
        String userId = object.getString("id");
        String password = object.getString("password");
        waiting.remove(pending);
        answerPassword(pending, userId, password);
      } else {
        String type = object.getString("type");
        waiting.remove(pending);
        respondGet(
            pending,
            new GetCredentialResponse(new Credential(type, bundle(object.optJSONObject("data")))));
        event(pending, "answered", type);
      }
    } else {
      throw new IllegalArgumentException(
          "answer a "
              + (pending.get != null ? "get" : "create")
              + " with "
              + (pending.get != null
                  ? "{\"id\",\"password\"}, {\"type\",\"data\"}, google, none or cancel"
                  : "save (and data), none or cancel"));
    }
    return describe(pending).put("answered", true).object();
  }

  // --- Passkeys: Google Password Manager's sheets -------------------------------------------

  /**
   * An {@code ask} answer to a GPM sheet: {@code continue} (the first entry, or Continue on the
   * create sheet), a {@code {"credentialId"}} or {@code {"id"}} entry, or {@code cancel}. False for
   * an answer the old protocol handles (a create's {@code save} with {@code data}, a get's {@code
   * {"type","data"}}).
   */
  private static boolean answerSheet(Request pending, Object answer, JSONObject c)
      throws JSONException {
    String name = pending.sheet.optString("sheet");
    if ("cancel".equals(answer)) {
      waiting.remove(pending);
      event(pending, "answered", "cancel");
      cancelSheet(pending, name);
      return true;
    }
    if ("anotherDevice".equals(answer) || "scanned".equals(answer) || "reset".equals(answer)
        || "saveAnotherWay".equals(answer)
        || (answer instanceof JSONObject && ((JSONObject) answer).has("provider"))) {
      return answerFlow(pending, name, answer);
    }
    if ("qrCode".equals(name) && answer instanceof JSONObject) return answerFlow(pending, name, answer);
    if ("passkeysLocked".equals(name)) return answerFlow(pending, name, answer);
    if (pending.create != null && "createOnAnotherDevice".equals(name) && "continue".equals(answer)) {
      waiting.remove(pending);
      event(pending, "answered", "continue");
      anotherDevice(pending, false);
      return true;
    }
    if (pending.create != null
        && "saveTo".equals(name)
        && ("continue".equals(answer) || "save".equals(answer))
        && !c.has("data")) {
      // "Save passkey to": continuing picks its first entry, which may be a third-party
      // provider's (with no Play services, the only kind there is).
      JSONArray entries = pending.sheet.optJSONArray("entries");
      if (entries == null || entries.length() == 0) {
        throw new IllegalArgumentException("the saveTo sheet has no entry to continue with");
      }
      return answerFlow(
          pending, name, new JSONObject().put("provider", entries.getJSONObject(0).getString("provider")));
    }
    if (pending.create != null) {
      if (("continue".equals(answer) || "save".equals(answer)) && !c.has("data")) {
        waiting.remove(pending);
        event(pending, "answered", "continue");
        createPasskey(pending, false);
        return true;
      }
      return false;
    }
    JSONArray entries = pending.sheet.optJSONArray("entries");
    JSONObject chosen = null;
    if ("continue".equals(answer) && entries != null && entries.length() > 0) {
      chosen = entries.getJSONObject(0);
    } else if ("continue".equals(answer)) {
      waiting.remove(pending);
      event(pending, "answered", "dismiss");
      cancelSheet(pending, name);
      return true;
    } else if (answer instanceof JSONObject && entries != null && ((JSONObject) answer).has("entry")) {
      int n = ((JSONObject) answer).getInt("entry");
      if (n < 0 || n >= entries.length()) {
        throw new IllegalArgumentException("the sheet has " + entries.length() + " entries, not " + n);
      }
      chosen = entries.getJSONObject(n);
    } else if (answer instanceof JSONObject && entries != null) {
      JSONObject wanted = (JSONObject) answer;
      for (int i = 0; i < entries.length(); i++) {
        JSONObject entry = entries.getJSONObject(i);
        if (wanted.has("credentialId")
            && wanted.getString("credentialId").equals(entry.optString("credentialId"))) {
          chosen = entry;
        } else if (wanted.has("id")
            && !wanted.has("password")
            && wanted.getString("id").equals(entry.optString("id"))) {
          chosen = entry;
        }
      }
      if (chosen == null && (wanted.has("credentialId") || !wanted.has("password"))) {
        if (wanted.has("type")) return false;
        throw new IllegalArgumentException("no such entry on the sheet: " + wanted);
      }
    }
    if (chosen == null) return false;
    waiting.remove(pending);
    choose(pending, chosen, false);
    return true;
  }

  /**
   * The answers of the flows past GPM's first sheet: {@code saveAnotherWay} ("Save passkey to"),
   * {@code {"provider"}} on it, {@code anotherDevice} (the QR code), {@code scanned} or a {@code
   * {"credentialId"}} on the QR code (the nearby phone answers), and {@code reset} on "Your
   * passkeys aren't unlocked".
   */
  private static boolean answerFlow(Request pending, String sheet, Object answer)
      throws JSONException {
    waiting.remove(pending);
    if ("passkeysLocked".equals(sheet)) {
      // GPM's reset screen ends the call however it is left, as on the emulator.
      if ("reset".equals(answer)) passkeys.reset();
      event(pending, "answered", "reset".equals(answer) ? "reset" : "dismiss");
      failCreate(pending, GPM, TIMED_OUT);
      return true;
    }
    if ("saveAnotherWay".equals(answer)) {
      saveTo(pending, false);
      return true;
    }
    if (answer instanceof JSONObject && ((JSONObject) answer).has("provider")) {
      String provider = ((JSONObject) answer).getString("provider");
      CredentialProviders.Entry third = providerEntry(pending, provider);
      if (third != null) {
        event(pending, "answered", "provider " + third.provider.flattenToShortString());
        if (pending.create != null) launchProviderCreate(pending, third);
        else launchProviderGet(pending, third);
      } else if ("anotherDevice".equals(provider)) {
        anotherDevice(pending, false);
      } else if ("gpm".equals(provider) && pending.create != null) {
        pending.sheet = createSheet(pending.requestJson);
        waiting.add(pending);
        event(pending, "waiting", null);
      } else {
        waiting.add(pending);
        throw new IllegalArgumentException(
            "no provider " + provider + " on the sheet: gpm, anotherDevice, or a provider's label"
                + " or component");
      }
      return true;
    }
    if ("anotherDevice".equals(answer)) {
      anotherDevice(pending, false);
      return true;
    }
    // On the QR code: the nearby phone scanned it.
    if (passkeys == null || !passkeys.otherDevice()) {
      waiting.add(pending);
      throw new IllegalArgumentException(
          "no phone is nearby to scan the QR code: {\"cmd\":\"passkeys\",\"otherDevice\":true}");
    }
    String credentialId =
        answer instanceof JSONObject ? ((JSONObject) answer).optString("credentialId", null) : null;
    scanned(pending, credentialId);
    return true;
  }

  /** Whether a get goes through the sheets: a passkey option with GPM, or third-party providers. */
  private static boolean viaSheet(GetCredentialRequest request) {
    return (asksFor(request, PUBLIC_KEY) && passkeys != null)
        || !CredentialProviders.enabled(app()).isEmpty()
        // A watch's selector also opens for passwords, with nothing saved too.
        || (FormFactor.current() == FormFactor.WEAR && asksFor(request, PASSWORD));
  }

  /**
   * "Save passkey to": Google Password Manager (with Play services), each enabled provider's
   * create entries (asked with {@code onBeginCreateCredential}), and another device. [auto]: the
   * first provider entry when there is no Google Password Manager to save to.
   */
  private static void saveTo(Request pending, boolean auto) {
    CredentialProviders.beginCreate(
        app(),
        pending.create,
        found -> {
          synchronized (Credentials.class) {
            if (pending.withdrawn) return;
            pending.providerEntries = new ArrayList<>(found);
            try {
              JSONArray entries = new JSONArray();
              if (passkeys != null) {
                entries.put(
                    new JSONObject()
                        .put("kind", "provider")
                        .put("provider", "gpm")
                        .put("title", GPM)
                        .put("account", account()));
              }
              for (int i = 0; i < found.size(); i++) entries.put(providerEntryJson(found.get(i), i));
              if (passkeys != null) {
                entries.put(
                    new JSONObject()
                        .put("kind", "anotherDevice")
                        .put("provider", "anotherDevice")
                        .put("title", "Another device"));
              }
              pending.sheet =
                  new Protocol.Json()
                      .put("sheet", "saveTo")
                      .put("title", "Save passkey to")
                      .put("entries", entries)
                      .object();
            } catch (JSONException e) {
              throw new IllegalStateException(e);
            }
            if (auto) {
              if (found.isEmpty()) {
                event(pending, "answered", "cancel");
                failCreate(
                    pending, CreateCredentialException.TYPE_NO_CREATE_OPTIONS, "No create options available.");
              } else {
                event(pending, "answered", "provider " + found.get(0).provider.flattenToShortString());
                launchProviderCreate(pending, found.get(0));
              }
              return;
            }
            waiting.add(pending);
            event(pending, "waiting", null);
          }
        });
  }

  /** An entry of a third-party provider, as the sheet's event shows it. */
  private static JSONObject providerEntryJson(CredentialProviders.Entry entry, int index)
      throws JSONException {
    return new JSONObject()
        .put("kind", "unlock".equals(entry.kind) ? "unlock" : "provider")
        .put("provider", entry.providerLabel)
        .put("component", entry.provider.flattenToShortString())
        .put("index", index)
        .put("title", entry.title)
        .put("subtitle", entry.subtitle)
        .put("type", entry.type);
  }

  /** The provider entry an answer names: its index, label or component. */
  private static CredentialProviders.Entry providerEntry(Request pending, String which) {
    for (int i = 0; i < pending.providerEntries.size(); i++) {
      CredentialProviders.Entry entry = pending.providerEntries.get(i);
      if (which.equals(Integer.toString(i))
          || which.equals(entry.providerLabel)
          || which.equals(entry.provider.flattenToShortString())
          || which.equals(entry.provider.flattenToString())
          || which.equals(entry.provider.getPackageName())) {
        return entry;
      }
    }
    return null;
  }

  /**
   * The chosen create entry: its PendingIntent started in the provider's app for a result, with
   * the whole request; the provider's answer, error or a back-out is the app's.
   */
  private static void launchProviderCreate(Request pending, CredentialProviders.Entry entry) {
    CredentialProviders.start(
        entry.pendingIntent,
        CredentialProviders.createFillIn(app(), pending.create),
        (code, data) -> {
          synchronized (Credentials.class) {
            android.credentials.CreateCredentialResponse response =
                CredentialProviders.extra(
                    data,
                    android.service.credentials.CredentialProviderService.EXTRA_CREATE_CREDENTIAL_RESPONSE,
                    android.credentials.CreateCredentialResponse.class);
            CreateCredentialException error =
                CredentialProviders.extra(
                    data,
                    android.service.credentials.CredentialProviderService.EXTRA_CREATE_CREDENTIAL_EXCEPTION,
                    CreateCredentialException.class);
            if (response != null && code == android.app.Activity.RESULT_OK) {
              respondCreate(pending, response);
              event(pending, "saved", "provider " + entry.provider.flattenToShortString());
            } else if (error != null) {
              failCreate(pending, error.getType(), String.valueOf(error.getMessage()));
            } else {
              failCreate(
                  pending, CreateCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
            }
          }
        });
  }

  /**
   * The chosen credential entry or unlock action: its PendingIntent started in the provider's app
   * for a result. A credential is the app's answer; an unlock's answer is the provider's entries,
   * which take its place on the sheet.
   */
  private static void launchProviderGet(Request pending, CredentialProviders.Entry entry) {
    boolean unlock = "unlock".equals(entry.kind);
    CredentialProviders.start(
        entry.pendingIntent,
        unlock
            ? CredentialProviders.unlockFillIn(app(), pending.get, entry.provider)
            : CredentialProviders.getFillIn(app(), pending.get, entry.optionId),
        (code, data) -> {
          synchronized (Credentials.class) {
            if (unlock) {
              android.service.credentials.BeginGetCredentialResponse unlocked =
                  CredentialProviders.extra(
                      data,
                      android.service.credentials.CredentialProviderService.EXTRA_BEGIN_GET_CREDENTIAL_RESPONSE,
                      android.service.credentials.BeginGetCredentialResponse.class);
              if (unlocked == null || code != android.app.Activity.RESULT_OK) {
                failGet(pending, GetCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
                return;
              }
              List<CredentialProviders.Entry> next = new ArrayList<>();
              for (CredentialProviders.Entry old : pending.providerEntries) {
                if (!old.provider.equals(entry.provider)) next.add(old);
              }
              next.addAll(CredentialProviders.entries(entry.provider, entry.providerLabel, unlocked));
              pending.providerEntries = next;
              showPasskeySheet(pending, pending.gpmKeys);
              return;
            }
            android.credentials.GetCredentialResponse response =
                CredentialProviders.extra(
                    data,
                    android.service.credentials.CredentialProviderService.EXTRA_GET_CREDENTIAL_RESPONSE,
                    android.credentials.GetCredentialResponse.class);
            GetCredentialException error =
                CredentialProviders.extra(
                    data,
                    android.service.credentials.CredentialProviderService.EXTRA_GET_CREDENTIAL_EXCEPTION,
                    GetCredentialException.class);
            if (response != null && code == android.app.Activity.RESULT_OK) {
              respondGet(pending, response);
              event(pending, "answered", "provider " + entry.provider.flattenToShortString());
            } else if (error != null) {
              failGet(pending, error.getType(), String.valueOf(error.getMessage()));
            } else {
              failGet(pending, GetCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
            }
          }
        });
  }

  /**
   * "Use another device" / "Another device": GPM's QR code, which a nearby phone scans to create or
   * use a passkey there (hybrid). [auto]: scanned at once if a phone is nearby, else backed out of.
   */
  private static void anotherDevice(Request pending, boolean auto) {
    if (pending.create != null && pending.createProblem == null) {
      // The phone saves a passkey for this rp.id only if its asset links name the app, as here.
      Passkeys provider = passkeys;
      String pkg = app().getPackageName();
      JSONObject rp = parse(pending.requestJson).optJSONObject("rp");
      String rpId = rp == null ? "" : rp.optString("id", "");
      offMain(
          "passkey-asset-links",
          () -> {
            String problem = rpId.isEmpty() ? "no rp.id" : provider.verify(pkg, rpId);
            onMain(
                () -> {
                  synchronized (Credentials.class) {
                    if (pending.withdrawn) return;
                    if (problem != null) {
                      failCreate(pending, CREATE_DOM + "TYPE_DATA_ERROR", "RP ID cannot be validated.");
                      return;
                    }
                    pending.createProblem = "";
                    anotherDevice(pending, auto);
                  }
                });
          });
      return;
    }
    String uri = "FIDO:/" + qrDigits();
    pending.sheet =
        new Protocol.Json()
            .put("sheet", "qrCode")
            .put(
                "title",
                pending.create != null
                    ? "Choose a device for your passkey"
                    : "Choose which device has your passkey")
            .put("uri", uri)
            .put("otherDevice", passkeys.otherDevice())
            .object();
    if (!auto) {
      waiting.add(pending);
      event(pending, "waiting", null);
      return;
    }
    if (!passkeys.otherDevice()) {
      event(pending, "answered", "cancel");
      cancelSheet(pending, "qrCode");
      return;
    }
    event(pending, "answered", "scanned");
    scanned(pending, null);
  }

  /** The nearby phone scanned the QR code: it creates the passkey, or signs with one of its own. */
  private static void scanned(Request pending, String credentialId) {
    String pkg = app().getPackageName();
    try {
      if (pending.create != null) {
        if (!supportsEs256(pending.requestJson)) {
          failCreate(pending, CREATE_DOM + "TYPE_NOT_SUPPORTED_ERROR", NO_ALGORITHM);
          return;
        }
        if (passkeys.otherDeviceExcluded(pending.requestJson)) {
          failCreate(
              pending,
              CREATE_DOM + "TYPE_INVALID_STATE_ERROR",
              "One of the excluded credentials exists on the local device.");
          return;
        }
        Bundle data = new Bundle();
        data.putString(KEY_REGISTRATION_RESPONSE, passkeys.registerOnOtherDevice(pkg, pending.requestJson));
        respondCreate(pending, new CreateCredentialResponse(data));
        event(pending, "saved", "passkey on another device");
        return;
      }
      // Only an option whose rpId's asset links name the app; the phone's passkey for it.
      String chosen = null;
      String chosenJson = null;
      for (String json : pending.verifiedOptions) {
        JSONArray keys = passkeys.otherDeviceCandidates(json);
        for (int i = 0; i < keys.length() && chosen == null; i++) {
          String id = keys.getJSONObject(i).getString("credentialId");
          if (credentialId == null || credentialId.equals(id)) {
            chosen = id;
            chosenJson = json;
          }
        }
        if (chosen != null) break;
      }
      if (chosen == null) {
        // The phone has none this app may use: the person backs out.
        cancelSheet(pending, "qrCode");
        return;
      }
      Bundle data = new Bundle();
      data.putString(
          KEY_AUTHENTICATION_RESPONSE, passkeys.otherDeviceAssertion(pkg, chosen, chosenJson));
      respondGet(pending, new GetCredentialResponse(new Credential(PUBLIC_KEY, data)));
      event(pending, "answered", "passkey " + chosen + " on another device");
    } catch (Exception e) {
      if (pending.create != null) {
        failCreate(pending, CREATE_DOM + "TYPE_UNKNOWN_ERROR", String.valueOf(e.getMessage()));
      } else {
        failGet(pending, GET_DOM + "TYPE_UNKNOWN_ERROR", String.valueOf(e.getMessage()));
      }
    }
  }

  private static String qrDigits() {
    StringBuilder out = new StringBuilder();
    java.util.Random random = new java.security.SecureRandom();
    for (int i = 0; i < 40; i++) out.append((char) ('0' + random.nextInt(10)));
    return out.toString();
  }

  /** GPM's first sheet on a device with no Google account: the passkey can only go to a phone. */
  private static JSONObject anotherDeviceCreateSheet(String requestJson) {
    JSONObject user = parse(requestJson).optJSONObject("user");
    return new Protocol.Json()
        .put("sheet", "createOnAnotherDevice")
        .put("title", "Create passkey on another device?")
        .put("displayName", user == null ? "" : user.optString("displayName", ""))
        .put("userName", user == null ? "" : user.optString("name", ""))
        .object();
  }

  /**
   * A sheet with nothing to pick: under {@code ask} it waits for an answer, otherwise it is
   * dismissed at once, which cancels the request.
   */
  private static void showEmptySheet(Request pending) {
    if ("ask".equals(policy)) {
      waiting.add(pending);
      event(pending, "waiting", null);
      return;
    }
    event(pending, "answered", "dismiss");
    cancelSheet(pending, pending.sheet.optString("sheet"));
  }

  /** The person backed out of [sheet]: the error the app gets for it. */
  private static void cancelSheet(Request pending, String sheet) {
    boolean hybrid = "chooseDevice".equals(sheet) || "qrCode".equals(sheet);
    if (pending.create != null && hybrid) {
      failCreate(pending, CREATE_DOM + "TYPE_NOT_ALLOWED_ERROR", NOT_ALLOWED);
    } else if (pending.create != null) {
      failCreate(pending, CreateCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
    } else if (hybrid) {
      failGet(pending, GET_DOM + "TYPE_NOT_ALLOWED_ERROR", NOT_ALLOWED);
    } else {
      failGet(pending, GetCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
    }
  }

  private static android.app.Application app() {
    return org.robolectric.RuntimeEnvironment.getApplication();
  }

  private static String appLabel() {
    android.app.Application app = app();
    CharSequence label = app.getApplicationInfo().loadLabel(app.getPackageManager());
    return label == null ? app.getPackageName() : label.toString();
  }

  private static boolean deviceSecure() {
    android.app.KeyguardManager keyguard =
        app().getSystemService(android.app.KeyguardManager.class);
    return keyguard != null && keyguard.isDeviceSecure();
  }

  /** GPM's display of an app's passwords: its package reversed ({@code probe.schimke.ee}). */
  private static String packageDomain() {
    String[] parts = app().getPackageName().split("\\.");
    StringBuilder out = new StringBuilder();
    for (int i = parts.length - 1; i >= 0; i--) {
      if (out.length() > 0) out.append('.');
      out.append(parts[i]);
    }
    return out.toString();
  }

  private static void onMain(Runnable runnable) {
    new android.os.Handler(android.os.Looper.getMainLooper()).post(runnable);
  }

  /** Where asset links are checked: off the main thread, as they may be fetched. Tests run inline. */
  static volatile java.util.concurrent.Executor checks =
      runnable -> {
        Thread thread = new Thread(runnable, "passkey-asset-links");
        thread.setDaemon(true);
        thread.start();
      };

  private static void offMain(String name, Runnable runnable) {
    checks.execute(runnable);
  }

  private static JSONObject parse(String json) {
    try {
      return json == null ? new JSONObject() : new JSONObject(json);
    } catch (JSONException e) {
      return new JSONObject();
    }
  }

  private static JSONObject copy(JSONObject json) {
    try {
      return new JSONObject(json.toString());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String account() {
    Passkeys provider = passkeys;
    String account = provider == null ? null : provider.account();
    return account == null ? "" : account;
  }

  /** GPM's first sheet for a passkey create, shown before anything is checked. */
  private static JSONObject createSheet(String requestJson) {
    JSONObject user = parse(requestJson).optJSONObject("user");
    return new Protocol.Json()
        .put("sheet", "createPasskey")
        .put("title", "Create passkey to sign in to " + appLabel() + "?")
        .put("account", account())
        .put("displayName", user == null ? "" : user.optString("displayName", ""))
        .put("userName", user == null ? "" : user.optString("name", ""))
        .object();
  }

  /**
   * After the create sheet's Continue: asset links, the screen lock, then the key, in the order
   * Google Password Manager checks them. [auto]: the screen lock succeeds at once.
   */
  private static void createPasskey(Request pending, boolean auto) {
    Passkeys provider = passkeys;
    String failure = provider.failure();
    if ("timeout".equals(failure)) {
      failCreate(pending, GPM, TIMED_OUT);
      return;
    }
    if ("locked".equals(failure)) {
      pending.sheet =
          new Protocol.Json()
              .put("sheet", "passkeysLocked")
              .put("title", "Your passkeys aren't unlocked")
              .put("account", account())
              .object();
      if (auto) {
        event(pending, "answered", "dismiss");
        failCreate(pending, GPM, TIMED_OUT);
      } else {
        waiting.add(pending);
        event(pending, "waiting", null);
      }
      return;
    }
    String json = pending.requestJson;
    String pkg = app().getPackageName();
    JSONObject rp = parse(json).optJSONObject("rp");
    String rpId = rp == null ? "" : rp.optString("id", "");
    offMain(
        "passkey-asset-links",
        () -> {
          String problem = rpId.isEmpty() ? "no rp.id" : provider.verify(pkg, rpId);
          onMain(() -> afterCreateCheck(pending, provider, pkg, json, problem, auto));
        });
  }

  private static synchronized void afterCreateCheck(
      Request pending, Passkeys provider, String pkg, String json, String problem, boolean auto) {
    // The app cancelled while asset links were checked: nothing more happens, nothing is saved.
    if (pending.withdrawn) return;
    if (problem != null) {
      failCreate(pending, CREATE_DOM + "TYPE_DATA_ERROR", "RP ID cannot be validated.");
      return;
    }
    if (!supportsEs256(json)) {
      failCreate(pending, CREATE_DOM + "TYPE_NOT_SUPPORTED_ERROR", NO_ALGORITHM);
      return;
    }
    if (!deviceSecure()) {
      pending.sheet =
          new Protocol.Json()
              .put("sheet", "setUpScreenLock")
              .put("title", "Set up screen lock to create passkeys")
              .object();
      event(pending, "answered", "cancel");
      failCreate(pending, CREATE_DOM + "TYPE_CONSTRAINT_ERROR", "Screen lock is missing.");
      return;
    }
    pending.dismissPrompt = screenLock(
        auto,
        ok -> {
          synchronized (Credentials.class) {
            pending.dismissPrompt = null;
            // Cancelled during the screen lock: the key isn't saved, and an old one isn't replaced.
            if (pending.withdrawn) return;
            if (!ok) {
              failCreate(
                  pending,
                  CreateCredentialException.TYPE_USER_CANCELED,
                  "[16] Canceled on BiometricPromptFragment.");
              return;
            }
            if (provider.excluded(json)) {
              failCreate(
                  pending,
                  CREATE_DOM + "TYPE_INVALID_STATE_ERROR",
                  "One of the excluded credentials exists on the local device.");
              return;
            }
            try {
              Bundle data = new Bundle();
              data.putString(KEY_REGISTRATION_RESPONSE, provider.register(pkg, json));
              respondCreate(pending, new CreateCredentialResponse(data));
              event(pending, "saved", "passkey");
            } catch (Exception e) {
              failCreate(pending, CREATE_DOM + "TYPE_DATA_ERROR", String.valueOf(e.getMessage()));
            }
          }
        });
  }

  static final String NO_ALGORITHM = "None of the algorithms are supported to generate keys";

  /**
   * Whether the create request lets GPM make its one kind of key, ES256 (P-256): {@code
   * pubKeyCredParams} names {@code -7}, or names nothing (WebAuthn's default includes it).
   */
  static boolean supportsEs256(String requestJson) {
    JSONArray params = parse(requestJson).optJSONArray("pubKeyCredParams");
    if (params == null || params.length() == 0) return true;
    for (int i = 0; i < params.length(); i++) {
      JSONObject param = params.optJSONObject(i);
      if (param != null && param.optInt("alg", 0) == -7) return true;
    }
    return false;
  }

  /** GPM's screen-lock prompt: returns what withdraws it. */
  private static Runnable screenLock(boolean auto, java.util.function.Consumer<Boolean> done) {
    return SystemPrompts.screenLock(
        "Google Password Manager",
        "Use your screen lock",
        appLabel() + " needs to verify it's you.",
        auto,
        done);
  }

  /** Every passkey option's request JSON, in order. */
  private static List<String> passkeyRequests(GetCredentialRequest request) {
    List<String> out = new ArrayList<>();
    for (CredentialOption option : request.getCredentialOptions()) {
      if (PUBLIC_KEY.equals(option.getType())) {
        out.add(option.getCredentialRetrievalData().getString(KEY_REQUEST_JSON));
      }
    }
    return out;
  }

  /**
   * A get with a passkey option: the {@code rpId}'s passkeys this app may use (asset links checked
   * off the main thread), and saved passwords if it asks for them, on GPM's sheet.
   */
  private static void offerPasskeys(Request pending) {
    Passkeys provider = passkeys;
    pending.options = passkeyRequests(pending.get);
    pending.requestJson = pending.options.isEmpty() ? null : pending.options.get(0);
    String pkg = app().getPackageName();
    List<String> options = new ArrayList<>(pending.options);
    offMain(
        "passkey-asset-links",
        () -> {
          // Each option on its own: its rpId's asset links, its allowCredentials, its challenge.
          JSONArray keys = new JSONArray();
          List<String> verified = new ArrayList<>();
          Map<String, String> problems = new LinkedHashMap<>();
          java.util.Set<String> seen = new java.util.HashSet<>();
          for (int i = 0; provider != null && i < options.size(); i++) {
            String json = options.get(i);
            String rpId = parse(json).optString("rpId", "");
            String problem =
                rpId.isEmpty()
                    ? "no rpId"
                    : problems.computeIfAbsent(rpId, id -> String.valueOf(provider.verify(pkg, id)));
            if (!"null".equals(problem) && problem != null) continue;
            verified.add(json);
            try {
              JSONArray found = provider.candidates(json);
              for (int k = 0; k < found.length(); k++) {
                JSONObject key = found.getJSONObject(k);
                if (seen.add(key.getString("credentialId"))) keys.put(key.put("option", i));
              }
            } catch (JSONException e) {
              // No candidates from this option.
            }
          }
          onMain(
              () -> {
                pending.verifiedOptions = verified;
                pending.gpmKeys = keys;
                if (CredentialProviders.enabled(app()).isEmpty()) {
                  showPasskeySheet(pending, keys);
                  return;
                }
                // The third-party providers too, each asked with onBeginGetCredential.
                CredentialProviders.beginGet(
                    app(),
                    pending.get,
                    found -> {
                      synchronized (Credentials.class) {
                        pending.providerEntries = new ArrayList<>(found);
                      }
                      showPasskeySheet(pending, keys);
                    });
              });
        });
  }

  /** The first verified option the nearby phone has a passkey for, or null. */
  private static String otherDeviceOption(Request pending) throws JSONException {
    for (String json : pending.verifiedOptions) {
      if (passkeys.otherDeviceCandidates(json).length() > 0) return json;
    }
    return null;
  }

  private static synchronized void showPasskeySheet(Request pending, JSONArray keys) {
    if (pending.withdrawn) return;
    try {
      JSONArray entries = new JSONArray();
      for (int i = 0; i < keys.length(); i++) {
        JSONObject key = keys.getJSONObject(i);
        entries.put(
            new JSONObject()
                .put("kind", "passkey")
                .put("credentialId", key.getString("credentialId"))
                .put("displayName", key.optString("displayName"))
                .put("userName", key.optString("userName"))
                .put("option", key.optInt("option", 0)));
      }
      if (asksFor(pending.get, PASSWORD)) {
        for (String id : passwords.keySet()) {
          entries.put(
              new JSONObject().put("kind", "password").put("id", id).put("domain", packageDomain()));
        }
      }
      for (int i = 0; i < pending.providerEntries.size(); i++) {
        entries.put(providerEntryJson(pending.providerEntries.get(i), i));
      }
      String label = appLabel();
      if (entries.length() == 0) {
        Bundle google = "auto".equals(policy) ? google(pending.get) : null;
        if (google != null) {
          answerGoogle(pending, google);
          return;
        }
        boolean watch = FormFactor.current() == FormFactor.WEAR;
        if (watch && (asksFor(pending.get, PUBLIC_KEY) || asksFor(pending.get, PASSWORD))) {
          // A watch's selector opens with nothing to choose too (Wear OS 6): "Sign-in Options"
          // (Manage sign-ins, Open Google Password Manager) and "Dismiss", which cancels.
          pending.sheet =
              new Protocol.Json()
                  .put("sheet", "chooseSignIn")
                  .put("title", "Choose a sign in")
                  .put("options", new JSONArray().put("Sign-in Options").put("Dismiss"))
                  .object();
          showEmptySheet(pending);
          return;
        }
        if (!asksFor(pending.get, PUBLIC_KEY)) {
          // Passwords or Google only, nothing anywhere: no sheet, as on a device, and the same
          // failure as without a provider sheet.
          failWithoutCredential(pending);
          return;
        }
        // A person with their phone nearby signs in with it: the QR code, scanned. Only for a
        // relying party whose asset links name the app, as for this phone's own passkeys.
        if ("auto".equals(policy)
            && passkeys != null
            && passkeys.otherDevice()
            && otherDeviceOption(pending) != null) {
          anotherDevice(pending, true);
          return;
        }
        JSONArray allow = parse(pending.requestJson).optJSONArray("allowCredentials");
        pending.sheet =
            allow != null && allow.length() > 0
                ? new Protocol.Json()
                    .put("sheet", "chooseDevice")
                    .put("title", "Choose which device has your passkey")
                    .object()
                : new Protocol.Json()
                    .put("sheet", "noCredentials")
                    .put("title", "Sign in another way")
                    .object();
      } else {
        String title;
        boolean passkeysOnly = true;
        for (int i = 0; i < entries.length(); i++) {
          JSONObject entry = entries.getJSONObject(i);
          boolean isPasskey =
              "passkey".equals(entry.getString("kind"))
                  || ("provider".equals(entry.getString("kind"))
                      && PUBLIC_KEY.equals(entry.optString("type")));
          if (!isPasskey) passkeysOnly = false;
        }
        if (entries.length() > 1 && passkeysOnly) title = "Choose a saved passkey for " + label;
        else if (entries.length() > 1) title = "Choose an account for " + label;
        else if (passkeysOnly) {
          title = "Use your saved passkey for " + label;
        } else {
          title = "Use your saved password for " + label;
        }
        pending.sheet =
            new Protocol.Json()
                .put("sheet", entries.length() > 1 ? "chooseAccount" : "useCredential")
                .put("title", title)
                .put("account", account())
                .put("entries", entries)
                .object();
      }
      if (entries.length() == 0) {
        showEmptySheet(pending);
        return;
      }
      if ("ask".equals(policy)) {
        waiting.add(pending);
        event(pending, "waiting", null);
        return;
      }
      choose(pending, entries.getJSONObject(0), true);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The person picked [entry]: a password is returned, a passkey after the screen lock. */
  private static void choose(Request pending, JSONObject entry, boolean auto) {
    String kind = entry.optString("kind");
    if ("provider".equals(kind) || "unlock".equals(kind)) {
      int index = entry.optInt("index", -1);
      if (index >= 0 && index < pending.providerEntries.size()) {
        CredentialProviders.Entry chosen = pending.providerEntries.get(index);
        event(pending, "answered", "provider " + chosen.provider.flattenToShortString());
        launchProviderGet(pending, chosen);
      }
      return;
    }
    if ("password".equals(entry.optString("kind"))) {
      String id = entry.optString("id");
      answerPassword(pending, id, passwords.get(id));
      return;
    }
    String credentialId = entry.optString("credentialId");
    if (!deviceSecure()) {
      // GPM can't verify the user, so it won't sign: it asks for a screen lock, and backing out of
      // that is the app's error.
      pending.sheet =
          new Protocol.Json()
              .put("sheet", "setUpScreenLock")
              .put("title", "Set up screen lock to use passkeys")
              .object();
      event(pending, "answered", "cancel");
      failGet(pending, GET_DOM + "TYPE_CONSTRAINT_ERROR", "Screen lock is missing.");
      return;
    }
    int option = entry.optInt("option", 0);
    String requestJson =
        option < pending.options.size() ? pending.options.get(option) : pending.requestJson;
    event(pending, "answered", "passkey " + credentialId);
    pending.dismissPrompt = screenLock(
        auto,
        ok -> {
          synchronized (Credentials.class) {
            pending.dismissPrompt = null;
            if (pending.withdrawn) return;
            if (!ok) {
              failGet(
                  pending,
                  GetCredentialException.TYPE_USER_CANCELED,
                  "[16] Canceled on BiometricPromptFragment.");
              return;
            }
            try {
              Bundle data = new Bundle();
              data.putString(
                  KEY_AUTHENTICATION_RESPONSE,
                  passkeys.assertion(app().getPackageName(), credentialId, requestJson));
              respondGet(pending, new GetCredentialResponse(new Credential(PUBLIC_KEY, data)));
            } catch (Exception e) {
              failGet(pending, GET_DOM + "TYPE_UNKNOWN_ERROR", String.valueOf(e.getMessage()));
            }
          }
        });
  }

  private static Bundle bundle(JSONObject data) throws JSONException {
    Bundle bundle = new Bundle();
    if (data == null) return bundle;
    for (Iterator<String> keys = data.keys(); keys.hasNext(); ) {
      String key = keys.next();
      bundle.putString(key, data.getString(key));
    }
    return bundle;
  }

  private Credentials() {}
}
