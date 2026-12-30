package ee.schimke.composeai.samples.play.firebaseauth;

import android.app.Activity;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.util.Base64;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.exceptions.GetCredentialException;
import com.google.android.gms.tasks.Task;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;
import com.google.firebase.auth.AuthResult;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.auth.GoogleAuthProvider;
import org.json.JSONException;
import org.json.JSONObject;

/** Signs in to Firebase in each way the emulator has and says in one line who is signed in. */
public class MainActivity extends Activity {
  static final String EMAIL = "grace@example.com";
  static final String PASSWORD = "not-a-secret";

  /** The last answer, null while one is awaited. */
  volatile String result;
  private final FirebaseAuth auth = FirebaseAuth.getInstance();
  private TextView text;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(24, 160, 24, 24);
    text = new TextView(this);
    column.addView(text);
    button(column, "Google", this::google);
    button(column, "Register", this::register);
    button(column, "Password", () -> password(PASSWORD));
    button(column, "Wrong password", () -> password(PASSWORD + "?"));
    button(column, "Token", this::token);
    button(column, "Sign out", this::signOut);
    setContentView(column);
    if (App.first == null) show("start " + who(auth.getCurrentUser()));
    else say("start", App.first);
  }

  private static void button(LinearLayout column, String label, Runnable action) {
    Button b = new Button(column.getContext());
    b.setText(label);
    b.setAllCaps(false);
    b.setOnClickListener(v -> action.run());
    column.addView(b);
  }

  private void show(String line) {
    result = line;
    text.setText(line);
    Log.i("FirebaseAuthFixture", line);
  }

  private void say(String what, Task<AuthResult> asked) {
    result = null;
    asked.addOnSuccessListener(r -> show(what + " " + who(r.getUser())))
        .addOnFailureListener(e -> show("failed " + e.getClass().getSimpleName()));
  }

  private static String who(FirebaseUser user) {
    if (user == null) return "nobody";
    return user.isAnonymous() ? "anonymous" : user.getEmail() + " " + user.getDisplayName();
  }

  void google() {
    result = null;
    CredentialManager.create(this).getCredentialAsync(this,
        new GetCredentialRequest.Builder()
            .addCredentialOption(new GetSignInWithGoogleOption.Builder("fixture.apps.googleusercontent.com").build()).build(),
        new CancellationSignal(), getMainExecutor(), new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
          @Override
          public void onResult(GetCredentialResponse answer) {
            String token = GoogleIdTokenCredential.createFrom(answer.getCredential().getData()).getIdToken();
            say("google", auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)));
          }

          @Override
          public void onError(GetCredentialException e) {
            show("failed " + e);
          }
        });
  }

  void register() {
    say("registered", auth.createUserWithEmailAndPassword(EMAIL, PASSWORD));
  }

  void password(String password) {
    say("password", auth.signInWithEmailAndPassword(EMAIL, password));
  }

  /** A fresh token, as an app gets for its server once the first has run out. */
  void token() {
    result = null;
    FirebaseUser user = auth.getCurrentUser();
    if (user == null) {
      show("no token");
      return;
    }
    user.getIdToken(true).addOnSuccessListener(t -> {
      String[] parts = t.getToken().split("\\.", -1);
      try {
        JSONObject claims = new JSONObject(new String(Base64.decode(parts[1], Base64.URL_SAFE)));
        show("token aud=" + claims.getString("aud") + " by=" + t.getSignInProvider() + " signed=" + !parts[2].isEmpty());
      } catch (JSONException e) {
        show("failed " + e);
      }
    }).addOnFailureListener(e -> show("failed " + e));
  }

  void signOut() {
    auth.signOut();
    show("signed out");
  }
}
