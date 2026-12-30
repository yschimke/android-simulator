package ee.schimke.composeai.samples.play.firebaseauth;

import android.app.Application;
import com.google.android.gms.tasks.Task;
import com.google.firebase.auth.AuthResult;
import com.google.firebase.auth.FirebaseAuth;

/** Signs in as early as an app can, which the real Firebase would refuse this one. */
public class App extends Application {
  /** Null when somebody is signed in from before. */
  static Task<AuthResult> first;

  @Override
  public void onCreate() {
    super.onCreate();
    FirebaseAuth auth = FirebaseAuth.getInstance();
    first = auth.getCurrentUser() == null ? auth.signInAnonymously() : null;
  }
}
