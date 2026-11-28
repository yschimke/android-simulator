package androidx.activity.result;

import android.content.Intent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/**
 * Test-only mirror of {@code androidx.activity.result.ActivityResultRegistry}, preserving the
 * {@code launchedKeys} check performed by AndroidX {@code doDispatch()}.
 */
public class ActivityResultRegistry {
  private final Map<String, Integer> keyToRc = new HashMap<>();
  private final Map<Integer, String> rcToKey = new HashMap<>();
  private final Map<String, IntConsumer> keyToCallback = new HashMap<>();
  private final List<String> launchedKeys = new ArrayList<>();

  public ActivityResultLauncher<Object> register(
      String key, int requestCode, IntConsumer callback) {
    keyToRc.put(key, requestCode);
    rcToKey.put(requestCode, key);
    keyToCallback.put(key, callback);
    return new ActivityResultLauncher<Object>() {
      @SuppressWarnings("unused")
      private final String registeredKey = key;

      @Override
      public void launch(Object input) {
        launchedKeys.add(key);
      }
    };
  }

  public boolean dispatchResult(int requestCode, int resultCode, Intent data) {
    String key = rcToKey.get(requestCode);
    if (key == null) return false;
    IntConsumer callback = keyToCallback.get(key);
    if (callback != null && launchedKeys.contains(key)) {
      launchedKeys.remove(key);
      callback.accept(resultCode);
    }
    return true;
  }
}
