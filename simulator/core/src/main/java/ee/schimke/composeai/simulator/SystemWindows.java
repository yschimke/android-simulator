package ee.schimke.composeai.simulator;

import android.content.Context;
import android.os.StrictMode;
import android.view.WindowManager;

/**
 * The simulator's own system UI (status bar, shade, keyboard) adds its windows through the app's
 * {@code Application}, as the system's UI process would through its own context. Asking a
 * non-visual context for the {@code WindowManager} is a {@code StrictMode} {@code
 * IncorrectContextUseViolation} charged to the app: an app whose debug build turns violations
 * into a crash (Home Assistant's {@code HAStrictMode}, say) would die of the simulator's call, not
 * its own. The lookup runs with the VM policy relaxed, then restores the app's.
 */
public final class SystemWindows {

  private SystemWindows() {}

  /** [context]'s {@code WindowManager}, looked up without reporting a StrictMode violation. */
  public static WindowManager of(Context context) {
    StrictMode.VmPolicy policy = StrictMode.getVmPolicy();
    StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX);
    try {
      return context.getSystemService(WindowManager.class);
    } finally {
      StrictMode.setVmPolicy(policy);
    }
  }
}
