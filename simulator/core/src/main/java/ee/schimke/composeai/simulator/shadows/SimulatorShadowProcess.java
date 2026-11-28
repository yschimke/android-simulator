package ee.schimke.composeai.simulator.shadows;

import android.os.Process;
import ee.schimke.composeai.simulator.AppProcesses;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowProcess;

/**
 * Robolectric's {@code Process} shadow, where {@code killProcess} of one of an app's other
 * processes ends it ({@link AppProcesses#kill}), as on a device; Robolectric only records the call.
 * Added to the shadow map by name, by {@code SimulatorSandbox}.
 */
@Implements(Process.class)
public class SimulatorShadowProcess extends ShadowProcess {

  @Implementation
  protected static void killProcess(int pid) {
    if (!AppProcesses.kill(pid)) ShadowProcess.killProcess(pid);
  }
}
