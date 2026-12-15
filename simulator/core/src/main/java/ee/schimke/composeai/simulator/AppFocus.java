package ee.schimke.composeai.simulator;

import java.util.function.Supplier;

/**
 * Whether this app is the one on its device's screen ({@code DeviceApps} keeps it), for what a
 * device lets only that app do: since Android 10 (a target of API 29 and up) an app in the
 * background reads no clipboard. An app alone on its device is always the one on screen.
 */
public final class AppFocus {

  private static volatile boolean foreground =
      !Boolean.getBoolean("composeai.simulator.device.background");

  /** Set while the simulator itself reads the clipboard: what it relays, it reads unrestricted. */
  private static final ThreadLocal<Boolean> system = ThreadLocal.withInitial(() -> false);

  private AppFocus() {}

  /** This app came on screen, or went to the background. */
  public static void set(boolean onScreen) {
    foreground = onScreen;
  }

  /**
   * Whether this app is currently in the foreground: on screen in this process, which may be one
   * of the app's other processes running an activity declared there.
   */
  public static boolean isForeground() {
    return foreground;
  }

  /** Runs [read] as the system, which the clipboard's restrictions do not apply to. */
  static <T> T asSystem(Supplier<T> read) {
    boolean before = system.get();
    system.set(true);
    try {
      return read.get();
    } finally {
      system.set(before);
    }
  }

  /**
   * Whether the clipboard is hidden from the app now: it shares a device with others, is in the
   * background (another app is on screen, or it is one of an app's other processes), targets API
   * 29 or later, and the simulator is not the one reading.
   */
  public static boolean clipboardHidden() {
    if (!DeviceBus.enabled() || system.get()) return false;
    if (foreground) return false;
    android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
    return app != null && app.getApplicationInfo().targetSdkVersion >= 29;
  }
}
