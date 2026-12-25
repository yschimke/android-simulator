package ee.schimke.composeai.samples.play.messaging;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import com.google.firebase.messaging.FirebaseMessaging;

/** Shows the registration token, then each message. */
public final class MainActivity extends Activity {
  private static MainActivity shown;
  private TextView text;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    text = new TextView(this);
    text.setPadding(40, 200, 40, 40);
    text.setText("WAITING");
    setContentView(text);
    shown = this;
    FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task ->
        text.setText(task.isSuccessful() ? "TOKEN " + task.getResult() : "ERR " + task.getException()));
  }

  @Override
  protected void onDestroy() {
    if (shown == this) shown = null;
    super.onDestroy();
  }

  static void show(String line) {
    MainActivity activity = shown;
    if (activity != null) activity.runOnUiThread(() -> activity.text.setText(line));
  }
}
