package androidx.activity.result;

import android.content.Intent;
import java.util.HashMap;
import java.util.Map;

/** Test-only mirror of {@code androidx.activity.result.ActivityResultRegistry}. */
public class ActivityResultRegistry {
  private final Map<String, Integer> keyToRc = new HashMap<>();
  private int lastRequestCode = -1;
  private int lastResultCode = Integer.MIN_VALUE;

  public ActivityResultLauncher<Object> register(String key, int requestCode) {
    keyToRc.put(key, requestCode);
    return new ActivityResultLauncher<Object>() {
      @SuppressWarnings("unused")
      private final String registeredKey = key;

      @Override
      public void launch(Object input) {}
    };
  }

  public boolean dispatchResult(int requestCode, int resultCode, Intent data) {
    this.lastRequestCode = requestCode;
    this.lastResultCode = resultCode;
    return true;
  }

  public int lastRequestCode() {
    return lastRequestCode;
  }

  public int lastResultCode() {
    return lastResultCode;
  }
}
