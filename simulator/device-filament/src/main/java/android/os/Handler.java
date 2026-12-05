package android.os;

/**
 * A stand-in for the class filament-jni's callbacks look up (common/CallbackUtils.cpp, widened to
 * the host). The 3D device view passes Executors, never a Handler.
 */
public class Handler {
  public boolean post(Runnable runnable) {
    runnable.run();
    return true;
  }
}
