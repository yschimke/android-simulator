package ee.schimke.composeai.samples.play.signin;

import android.accounts.Account;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.credentials.ClearCredentialStateRequest;
import androidx.credentials.CreateCredentialRequest;
import androidx.credentials.CreateCredentialResponse;
import androidx.credentials.CreatePasswordRequest;
import androidx.credentials.CreatePublicKeyCredentialRequest;
import androidx.credentials.CreatePublicKeyCredentialResponse;
import androidx.credentials.CreateRestoreCredentialRequest;
import androidx.credentials.CreateRestoreCredentialResponse;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CredentialOption;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.GetPasswordOption;
import androidx.credentials.GetPublicKeyCredentialOption;
import androidx.credentials.GetRestoreCredentialOption;
import androidx.credentials.PasswordCredential;
import androidx.credentials.PrepareGetCredentialResponse;
import androidx.credentials.PublicKeyCredential;
import androidx.credentials.RestoreCredential;
import androidx.credentials.exceptions.ClearCredentialException;
import androidx.credentials.exceptions.CreateCredentialException;
import androidx.credentials.exceptions.GetCredentialException;
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.BeginSignInRequest;
import com.google.android.gms.auth.api.identity.GetSignInIntentRequest;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.auth.api.identity.SavePasswordRequest;
import com.google.android.gms.auth.api.identity.SignInCredential;
import com.google.android.gms.auth.api.identity.SignInPassword;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.auth.api.signin.GoogleSignInClient;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.Scope;
import com.google.android.gms.tasks.Task;
import com.google.android.libraries.identity.googleid.GetGoogleIdOption;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;
import java.util.List;

/** Signs in with each of Google's clients and says in one line what came back. */
public class MainActivity extends Activity {
  static final String CLIENT = "fixture.apps.googleusercontent.com";
  static final int LEGACY = 1;
  static final int ONE_TAP = 2;
  static final int SAVE = 3;

  /** The last answer, null while one is awaited. */
  volatile String result;
  private TextView text;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(24, 160, 24, 24);
    text = new TextView(this);
    column.addView(text);
    button(column, "Legacy", this::legacy);
    button(column, "Silent", this::silent);
    button(column, "Sign out", this::signOut);
    button(column, "One Tap", () -> oneTap(false));
    button(column, "Google button", this::googleButton);
    button(column, "Authorize", this::authorize);
    button(column, "Save password", this::savePassword);
    button(column, "Credential", () -> credential(googleId(false)));
    button(column, "Credential button", () -> credential(new GetSignInWithGoogleOption.Builder(CLIENT).setNonce("n3").build()));
    button(column, "Create passkey", () -> create(new CreatePublicKeyCredentialRequest(registration("bXktdXNlcg"))));
    button(column, "Use passkey", () -> credential(new GetPublicKeyCredentialOption(signIn("[]"))));
    button(column, "Leave restore key", () -> create(new CreateRestoreCredentialRequest(registration("bXktdXNlcg"), true)));
    button(column, "Restore", () -> credential(new GetRestoreCredentialOption(signIn("[]"))));
    setContentView(column);
  }

  private static void button(LinearLayout column, String label, Runnable action) {
    Button b = new Button(column.getContext());
    b.setText(label);
    b.setAllCaps(false);
    b.setOnClickListener(v -> action.run());
    column.addView(b);
  }

  void show(String line) {
    result = line;
    text.setText(line);
    android.util.Log.i("SignInFixture", line);
  }

  private void failed(Exception e) {
    show("failed " + (e instanceof ApiException api ? api.getStatusCode() : e.toString()));
  }

  GoogleSignInClient client() {
    return GoogleSignIn.getClient(this, new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
        .requestIdToken(CLIENT).requestEmail().requestServerAuthCode(CLIENT).build());
  }

  void legacy() {
    result = null;
    startActivityForResult(client().getSignInIntent(), LEGACY);
  }

  void silent() {
    result = null;
    client().silentSignIn().addOnSuccessListener(a -> show(line(a))).addOnFailureListener(this::failed);
  }

  void signOut() {
    result = null;
    client().signOut().addOnSuccessListener(v -> show("signed out, last " + GoogleSignIn.getLastSignedInAccount(this)))
        .addOnFailureListener(this::failed);
  }

  void oneTap(boolean authorizedOnly) {
    result = null;
    Identity.getSignInClient(this).beginSignIn(BeginSignInRequest.builder()
            .setPasswordRequestOptions(BeginSignInRequest.PasswordRequestOptions.builder().setSupported(false).build())
            .setGoogleIdTokenRequestOptions(BeginSignInRequest.GoogleIdTokenRequestOptions.builder().setSupported(true)
                .setServerClientId(CLIENT).setNonce("n1").setFilterByAuthorizedAccounts(authorizedOnly).build()).build())
        .addOnSuccessListener(r -> start(r.getPendingIntent(), ONE_TAP)).addOnFailureListener(this::failed);
  }

  void googleButton() {
    result = null;
    Identity.getSignInClient(this).getSignInIntent(GetSignInIntentRequest.builder().setServerClientId(CLIENT).setNonce("n2").build())
        .addOnSuccessListener(p -> start(p, ONE_TAP)).addOnFailureListener(this::failed);
  }

  void authorize() {
    authorize(null);
  }

  /** For the account of an address, or whichever Play services takes. */
  void authorize(String email) {
    result = null;
    AuthorizationRequest.Builder request = AuthorizationRequest.builder()
        .setRequestedScopes(List.of(new Scope("https://www.googleapis.com/auth/drive.appdata"))).requestOfflineAccess(CLIENT);
    if (email != null) request.setAccount(new Account(email, "com.google"));
    Identity.getAuthorizationClient(this).authorize(request.build())
        .addOnSuccessListener(r -> show("authorized token=" + (r.getAccessToken() != null) + " code=" + (r.getServerAuthCode() != null)
            + " asks=" + r.hasResolution() + " " + r.getGrantedScopes())).addOnFailureListener(this::failed);
  }

  void savePassword() {
    result = null;
    Identity.getCredentialSavingClient(this).savePassword(SavePasswordRequest.builder()
            .setSignInPassword(new SignInPassword("ada", "engine")).build())
        .addOnSuccessListener(r -> start(r.getPendingIntent(), SAVE)).addOnFailureListener(this::failed);
  }

  private void start(PendingIntent screen, int request) {
    try {
      startIntentSenderForResult(screen.getIntentSender(), request, null, 0, 0, 0);
    } catch (IntentSender.SendIntentException e) {
      failed(e);
    }
  }

  static GetGoogleIdOption googleId(boolean authorizedOnly) {
    return new GetGoogleIdOption.Builder().setServerClientId(CLIENT).setNonce("n4").setFilterByAuthorizedAccounts(authorizedOnly).build();
  }

  void credential(CredentialOption option) {
    result = null;
    CredentialManager.create(this).getCredentialAsync(this, new GetCredentialRequest.Builder().addCredentialOption(option).build(),
        new CancellationSignal(), getMainExecutor(), shown());
  }

  private CredentialManagerCallback<GetCredentialResponse, GetCredentialException> shown() {
    return new CredentialManagerCallback<>() {
      @Override
      public void onResult(GetCredentialResponse response) {
        Credential c = response.getCredential();
        if (c instanceof PasswordCredential p) {
          show("password " + p.getId() + "/" + p.getPassword());
          return;
        }
        if (c instanceof PublicKeyCredential key) {
          show("signed " + key.getAuthenticationResponseJson());
          return;
        }
        if (c instanceof RestoreCredential key) {
          show("restored " + key.getAuthenticationResponseJson());
          return;
        }
        GoogleIdTokenCredential google = GoogleIdTokenCredential.createFrom(c.getData());
        show("credential " + google.getId() + " " + google.getDisplayName() + " " + claims(google.getIdToken()));
      }

      @Override
      public void onError(GetCredentialException e) {
        show("failed " + e.getClass().getSimpleName());
      }
    };
  }

  /** The way that asks first whether there is something to offer (Android 14). */
  void prepared(CredentialOption option) {
    result = null;
    CredentialManager manager = CredentialManager.create(this);
    manager.prepareGetCredentialAsync(new GetCredentialRequest.Builder().addCredentialOption(option).build(),
        new CancellationSignal(), getMainExecutor(), new CredentialManagerCallback<PrepareGetCredentialResponse, GetCredentialException>() {
          @Override
          public void onResult(PrepareGetCredentialResponse response) {
            manager.getCredentialAsync(MainActivity.this, response.getPendingGetCredentialHandle(), new CancellationSignal(),
                getMainExecutor(), shown());
          }

          @Override
          public void onError(GetCredentialException e) {
            show("not prepared " + e.getClass().getSimpleName());
          }
        });
  }

  void createPassword(String user, String password) {
    create(new CreatePasswordRequest(user, password));
  }

  void create(CreateCredentialRequest request) {
    result = null;
    CredentialManager.create(this).createCredentialAsync(this, request, new CancellationSignal(),
        getMainExecutor(), new CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>() {
          @Override
          public void onResult(CreateCredentialResponse response) {
            show(response instanceof CreatePublicKeyCredentialResponse key ? "registered " + key.getRegistrationResponseJson()
                : response instanceof CreateRestoreCredentialResponse key ? "left " + key.getResponseJson()
                : "created " + response.getClass().getSimpleName());
          }

          @Override
          public void onError(CreateCredentialException e) {
            show("failed " + (e instanceof CreatePublicKeyCredentialDomException dom ? dom.getDomError().getClass() : e.getClass()).getSimpleName());
          }
        });
  }

  /** What a server asks a new passkey with, for a user id. */
  static String registration(String userId) {
    return """
        {"rp": {"id": "example.com", "name": "Example"},
         "user": {"id": "%s", "name": "ada", "displayName": "Ada L"},
         "challenge": "Y3JlYXRl", "pubKeyCredParams": [{"type": "public-key", "alg": -7}], "extensions": {"credProps": true}}
        """.formatted(userId);
  }

  static String signIn(String allowed) {
    return "{\"rpId\": \"example.com\", \"challenge\": \"c2lnbg\", \"allowCredentials\": " + allowed + "}";
  }

  void clearState() {
    clearState(ClearCredentialStateRequest.TYPE_CLEAR_CREDENTIAL_STATE);
  }

  void clearState(String kind) {
    result = null;
    CredentialManager.create(this).clearCredentialStateAsync(new ClearCredentialStateRequest(kind), new CancellationSignal(),
        getMainExecutor(), new CredentialManagerCallback<Void, ClearCredentialException>() {
          @Override
          public void onResult(Void nothing) {
            show("cleared");
          }

          @Override
          public void onError(ClearCredentialException e) {
            show("failed " + e.getClass().getSimpleName());
          }
        });
  }

  @Override
  protected void onActivityResult(int request, int code, Intent data) {
    super.onActivityResult(request, code, data);
    try {
      if (request == LEGACY) {
        Task<GoogleSignInAccount> task = GoogleSignIn.getSignedInAccountFromIntent(data);
        show(line(task.getResult(ApiException.class)));
      } else if (request == ONE_TAP) {
        SignInCredential c = Identity.getSignInClient(this).getSignInCredentialFromIntent(data);
        show("one tap " + c.getId() + " " + c.getDisplayName() + " " + claims(c.getGoogleIdToken()));
      } else if (request == SAVE) {
        show("saved " + (code == RESULT_OK));
      }
    } catch (ApiException e) {
      failed(e);
    }
  }

  private static String line(GoogleSignInAccount a) {
    return "legacy " + a.getEmail() + " " + a.getDisplayName() + " id=" + (a.getId() != null) + " code=" + (a.getServerAuthCode() != null)
        + " " + claims(a.getIdToken());
  }

  /** What an app's server looks at in an ID token. */
  static String claims(String token) {
    try {
      org.json.JSONObject c = new org.json.JSONObject(new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1])));
      return "aud=" + c.getString("aud") + " nonce=" + c.optString("nonce", "none") + " email=" + c.getString("email");
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
