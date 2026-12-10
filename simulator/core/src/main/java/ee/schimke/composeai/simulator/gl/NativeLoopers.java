package ee.schimke.composeai.simulator.gl;

import android.os.Handler;
import android.os.Looper;

/**
 * The Java main thread's native {@code ALooper} on the bionic route ({@code
 * host-natives/bionic/platform.c}): on a device the main thread's Java {@code Looper} also waits on
 * the file descriptors native code adds to it, and runs their callbacks. GameActivity's native glue
 * (Unity 6's default entry point) adds a pipe there that its engine thread writes to. Here a native
 * thread waits on them, and {@link #post}s each time one is ready; {@link #dispatch}, registered by
 * {@code libandroid.so}, runs their callbacks on the main thread.
 */
public final class NativeLoopers {

  private NativeLoopers() {}

  private static volatile Handler main;

  /** Runs the main looper's ready callbacks; registered by the bionic route's libandroid.so. */
  static native void dispatch(long looper);

  /** Has the main thread run [looper]'s ready callbacks. Called from native code. */
  public static void post(long looper) {
    Handler handler = main;
    if (handler == null) main = handler = new Handler(Looper.getMainLooper());
    handler.post(() -> dispatch(looper));
  }
}
