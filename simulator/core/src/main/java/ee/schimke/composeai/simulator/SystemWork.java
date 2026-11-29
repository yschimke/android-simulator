package ee.schimke.composeai.simulator;

import android.os.StrictMode;

/**
 * The simulator's own work on the app's main thread (reading the view hierarchy, encoding a
 * screenshot), run under no {@code StrictMode} policy: on a device it is the system's, in another
 * process, and an app's death penalties (Home Assistant Companion's debug build fails fast on any
 * violation) must not take it for the app's. Robolectric's {@code AccessibilityNodeInfo.obtain}
 * makes a {@code View} on the application context ({@code detectIncorrectContextUse}), and {@code
 * Bitmap.compress} notes a slow call. The app's policies are back as they were afterwards.
 */
public final class SystemWork {

  private SystemWork() {}

  /** {@code ViewConfiguration.get(context)} for the simulator's own views and gestures. */
  public static android.view.ViewConfiguration viewConfiguration(android.content.Context context) {
    return run(() -> android.view.ViewConfiguration.get(context));
  }

  /** Work that may throw. */
  public interface Work<T, E extends Exception> {
    T get() throws E;
  }

  public static <T, E extends Exception> T run(Work<T, E> work) throws E {
    StrictMode.ThreadPolicy thread = StrictMode.getThreadPolicy();
    StrictMode.VmPolicy vm = StrictMode.getVmPolicy();
    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX);
    StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX);
    try {
      return work.get();
    } finally {
      StrictMode.setThreadPolicy(thread);
      StrictMode.setVmPolicy(vm);
    }
  }
}
