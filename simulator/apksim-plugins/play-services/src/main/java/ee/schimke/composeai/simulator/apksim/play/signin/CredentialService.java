package ee.schimke.composeai.simulator.apksim.play.signin;

import android.app.Application;
import android.app.PendingIntent;
import android.credentials.ClearCredentialStateRequest;
import android.credentials.CreateCredentialException;
import android.credentials.CreateCredentialRequest;
import android.credentials.CreateCredentialResponse;
import android.credentials.Credential;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.credentials.IClearCredentialStateCallback;
import android.credentials.ICreateCredentialCallback;
import android.credentials.ICredentialManager;
import android.credentials.IGetCredentialCallback;
import android.credentials.IPrepareGetCredentialCallback;
import android.credentials.PrepareGetCredentialResponseInternal;
import android.os.Binder;
import android.os.Bundle;
import android.os.ICancellationSignal;
import android.os.RemoteException;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.signin.GoogleAccounts.Account;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Android's credential service with Google as the one provider: what AndroidX's CredentialManager asks since Android 14.
 * It offers the device's Google accounts and the passwords and passkeys saved here.
 */
final class CredentialService extends ICredentialManager.Default {
  private static final String GOOGLE = "com.google.android.libraries.identity.googleid.";
  private static final String GOOGLE_ID_TOKEN = GOOGLE + "TYPE_GOOGLE_ID_TOKEN_CREDENTIAL";
  // AndroidX's names of a password's parts
  private static final String USER = "androidx.credentials.BUNDLE_KEY_ID";
  private static final String PASSWORD = "androidx.credentials.BUNDLE_KEY_PASSWORD";

  // A passkey's: the requests and answers are WebAuthn's JSON
  private static final String PASSKEY = "androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL";
  private static final String REQUEST = "androidx.credentials.BUNDLE_KEY_REQUEST_JSON";
  private static final String ONLY_WHAT_IS_THERE = "androidx.credentials.BUNDLE_KEY_PREFER_IMMEDIATELY_AVAILABLE_CREDENTIALS";
  private static final String CLIENT_DATA_HASH = "androidx.credentials.BUNDLE_KEY_CLIENT_DATA_HASH";
  private static final String REGISTERED = "androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON";
  private static final String SIGNED = "androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON";

  private static final String DOM_ERROR =
      "androidx.credentials.TYPE_%s_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_%s_ERROR";

  private final Application app;

  private CredentialService(Application app) {
    this.app = app;
  }

  static void install(PluginContext context) {
    Binder binder = new Binder();
    binder.attachInterface(new CredentialService(context.application()), DESCRIPTOR);
    context.addSystemService("credential", () -> binder);
  }

  @Override
  public boolean isServiceEnabled() {
    return true;
  }

  @Override
  public ICancellationSignal executeGetCredential(GetCredentialRequest request, IGetCredentialCallback callback, String pkg)
      throws RemoteException {
    PendingIntent chooser = chooser(request, callback);
    if (chooser == null) nothing(request, callback);
    else callback.onPendingIntent(chooser);
    return null;
  }

  /**
   * For a passkey a device then offers another device, which nobody has here: the app hears that the user closed that.
   * An app that wants only what is there says so.
   */
  private static void nothing(GetCredentialRequest request, IGetCredentialCallback callback) throws RemoteException {
    List<String> passkeys = request.getCredentialOptions().stream().filter(o -> o.getType().equals(PASSKEY))
        .map(o -> o.getCredentialRetrievalData().getString(REQUEST, "")).toList();
    if (passkeys.isEmpty() || request.getData().getBoolean(ONLY_WHAT_IS_THERE)) {
      callback.onError(GetCredentialException.TYPE_NO_CREDENTIAL, "No credentials available");
    } else if (passkeys.stream().anyMatch(Passkeys::named)) {
      callback.onError(DOM_ERROR.formatted("GET", "NOT_ALLOWED"), "User canceled the request");
    } else {
      callback.onError(GetCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
    }
  }

  /** Whether there is something to offer; the app shows the chooser later, and {@code callback} has its answer. */
  @Override
  public ICancellationSignal executePrepareGetCredential(GetCredentialRequest request, IPrepareGetCredentialCallback prepared,
      IGetCredentialCallback callback, String pkg) throws RemoteException {
    PendingIntent chooser = chooser(request, callback);
    Set<String> types = new HashSet<>();
    for (CredentialOption option : request.getCredentialOptions()) {
      if (chooser != null) types.add(option.getType());
    }
    prepared.onResponse(new PrepareGetCredentialResponseInternal(false, types, false, false, chooser));
    return null;
  }

  /** The screen that offers what the request asks for, null when there is nothing. */
  private PendingIntent chooser(GetCredentialRequest request, IGetCredentialCallback callback) {
    PlayServices.used("google");
    List<Account> offered = new ArrayList<>();
    String client = null;
    String nonce = null;
    Map<Passkeys.Key, Bundle> passkeys = new HashMap<>();
    for (CredentialOption option : request.getCredentialOptions()) {
      Bundle data = option.getCredentialRetrievalData();
      if (option.getType().equals(Credential.TYPE_PASSWORD_CREDENTIAL)) {
        offered.addAll(GoogleAccounts.passwords(app));
      } else if (option.getType().equals(PASSKEY)) {
        for (Passkeys.Key key : Passkeys.offered(app, data.getString(REQUEST, ""))) {
          if (passkeys.putIfAbsent(key, data) == null) offered.add(new Account(key.user(), null, key));
        }
      } else if (option.getType().equals(GOOGLE_ID_TOKEN)) {
        // The option of the "Sign in with Google" button has the same type and other names.
        boolean button = data.containsKey(GOOGLE + "siwg.BUNDLE_KEY_SERVER_CLIENT_ID");
        String names = GOOGLE + (button ? "siwg." : "");
        client = data.getString(names + "BUNDLE_KEY_SERVER_CLIENT_ID");
        nonce = data.getString(names + "BUNDLE_KEY_NONCE");
        boolean known = !button && data.getBoolean(names + "BUNDLE_KEY_FILTER_BY_AUTHORIZED_ACCOUNTS", true);
        offered.addAll(known ? GoogleAccounts.authorized(app) : GoogleAccounts.onDevice());
      } else {
        System.err.println("[apksim] Credential Manager: nothing to offer for " + option.getType());
      }
    }
    if (offered.isEmpty()) return null;
    String audience = client;
    String asked = nonce;
    return SignIn.screen((over, answer) -> AccountChooser.choose(over, app, offered, account -> {
      try {
        if (account == null) callback.onError(GetCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
        else if (account.passkey() == null) callback.onResponse(new GetCredentialResponse(credential(account, audience, asked)));
        else callback.onResponse(new GetCredentialResponse(signed(account.passkey(), passkeys.get(account.passkey()), request.getOrigin())));
      } catch (Passkeys.DomError e) {
        tell(() -> callback.onError(DOM_ERROR.formatted("GET", e.type), e.getMessage()));
      } catch (RemoteException gone) {
        // Nobody waits for it any more.
      }
    }));
  }

  private Credential signed(Passkeys.Key key, Bundle asked, String origin) throws Passkeys.DomError {
    Bundle data = new Bundle();
    data.putString(SIGNED, Passkeys.sign(key, asked.getString(REQUEST), caller(asked, origin)));
    return new Credential(PASSKEY, data);
  }

  /** {@code origin} is a web page's, given by a browser, which then has the client data too. */
  private WebAuthn.Caller caller(Bundle asked, String origin) {
    if (origin == null) return new WebAuthn.Caller(Passkeys.origin(app), app.getPackageName(), null);
    return new WebAuthn.Caller(origin, app.getPackageName(), asked.getByteArray(CLIENT_DATA_HASH));
  }

  private Credential credential(Account account, String client, String nonce) {
    Bundle data = new Bundle();
    if (!account.google()) {
      data.putString(USER, account.email());
      data.putString(PASSWORD, account.password());
      return new Credential(Credential.TYPE_PASSWORD_CREDENTIAL, data);
    }
    GoogleAccounts.authorize(app, account);
    data.putString(GOOGLE + "BUNDLE_KEY_ID", account.email());
    data.putString(GOOGLE + "BUNDLE_KEY_ID_TOKEN", GoogleAccounts.idToken(account, client, nonce));
    data.putString(GOOGLE + "BUNDLE_KEY_DISPLAY_NAME", account.name());
    data.putString(GOOGLE + "BUNDLE_KEY_GIVEN_NAME", account.givenName());
    data.putString(GOOGLE + "BUNDLE_KEY_FAMILY_NAME", account.familyName());
    return new Credential(GOOGLE_ID_TOKEN, data);
  }

  @Override
  public ICancellationSignal executeCreateCredential(CreateCredentialRequest request, ICreateCredentialCallback callback,
      String pkg) throws RemoteException {
    Bundle data = request.getCredentialData();
    if (request.getType().equals(Credential.TYPE_PASSWORD_CREDENTIAL) && data.getString(USER) != null) {
      GoogleAccounts.savePassword(app, data.getString(USER), data.getString(PASSWORD));
      callback.onResponse(new CreateCredentialResponse(new Bundle()));
    } else if (request.getType().equals(PASSKEY)) {
      AtomicBoolean cancelled = new AtomicBoolean();
      callback.onPendingIntent(SignIn.screen((over, answer) -> AccountChooser.create(over, app, user(data), yes -> {
        if (cancelled.get()) return;  // by the app, which has heard so
        try {
          if (!yes) {
            callback.onError(CreateCredentialException.TYPE_USER_CANCELED, "User cancelled the selector");
            return;
          }
          Bundle made = new Bundle();
          made.putString(REGISTERED, Passkeys.register(app, data.getString(REQUEST, ""), caller(data, request.getOrigin())));
          callback.onResponse(new CreateCredentialResponse(made));
        } catch (Passkeys.DomError e) {
          tell(() -> callback.onError(DOM_ERROR.formatted("CREATE", e.type), e.getMessage()));
        } catch (RemoteException gone) {
          // Nobody waits for it any more.
        }
      })));
      return new ICancellationSignal.Stub() {
        @Override
        public void cancel() {
          cancelled.set(true);
        }
      };
    } else {
      callback.onError(CreateCredentialException.TYPE_NO_CREATE_OPTIONS, "No create options available.");
    }
    return null;
  }

  /** Who a new passkey is for, as the request has it. */
  private static String user(Bundle asked) {
    try {
      JSONObject user = new JSONObject(asked.getString(REQUEST, "")).getJSONObject("user");
      return user.optString("displayName") + "\n" + user.optString("name");
    } catch (JSONException e) {
      return "";  // refused once the user has agreed
    }
  }

  private interface Told {
    void run() throws RemoteException;
  }

  private static void tell(Told callback) {
    try {
      callback.run();
    } catch (RemoteException gone) {
      // Nobody waits for it any more.
    }
  }

  @Override
  public ICancellationSignal clearCredentialState(ClearCredentialStateRequest request, IClearCredentialStateCallback callback,
      String pkg) throws RemoteException {
    GoogleAccounts.signOut(app);
    callback.onSuccess();
    return null;
  }
}
