package android.util;

/**
 * Where filament-jni sends Filament's native log (host-natives/filament/host/utils-log.patch), and
 * AndroidPlatform its own: warnings and errors go to stderr, the rest nowhere.
 */
public final class Log {
  private static final int WARN = 5;

  private Log() {}

  public static int println(int priority, String tag, String msg) {
    if (priority >= WARN) System.err.println(tag + ": " + msg);
    return 0;
  }

  public static int d(String tag, String msg) {
    return 0;
  }

  public static int d(String tag, String msg, Throwable tr) {
    return 0;
  }

  public static int w(String tag, String msg) {
    return println(WARN, tag, msg);
  }
}
