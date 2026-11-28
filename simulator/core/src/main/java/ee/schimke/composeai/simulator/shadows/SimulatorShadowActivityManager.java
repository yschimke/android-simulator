package ee.schimke.composeai.simulator.shadows;

import android.app.ActivityManager;
import ee.schimke.composeai.simulator.AppProcesses;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivityManager;

/**
 * Robolectric's {@code ActivityManager} shadow, answering {@code getRunningAppProcesses()} for an
 * app of several processes ({@link AppProcesses}) with the ones running now: Robolectric's own list
 * gains an entry for the app each time an {@code ActivityManager} is made. Added to the shadow map
 * by name, by {@code SimulatorSandbox}.
 */
@Implements(ActivityManager.class)
public class SimulatorShadowActivityManager extends ShadowActivityManager {

  @Implementation
  @Override
  protected List<ActivityManager.RunningAppProcessInfo> getRunningAppProcesses() {
    List<ActivityManager.RunningAppProcessInfo> processes = AppProcesses.runningProcesses();
    return processes != null ? processes : super.getRunningAppProcesses();
  }
}
