package ee.schimke.composeai.simulator.apksim.inspect;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.provider.Settings;
import java.util.Map;

/**
 * Values that the device has before the app starts, for whoever looks where they go: {@code
 * inspect.android-id} and {@code inspect.clipboard}.
 */
final class Marks {
  private Marks() {}

  static void put(Application app, Map<String, String> options) {
    String id = options.get("android-id");
    if (id != null) {
      Settings.Secure.putString(app.getContentResolver(), Settings.Secure.ANDROID_ID, id);
    }
    String text = options.get("clipboard");
    if (text != null) {
      app.getSystemService(ClipboardManager.class)
          .setPrimaryClip(ClipData.newPlainText("text", text));
    }
  }
}
