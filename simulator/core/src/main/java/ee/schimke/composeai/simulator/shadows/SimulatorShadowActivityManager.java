package ee.schimke.composeai.simulator.shadows;

import android.app.ActivityManager;
import android.content.pm.ConfigurationInfo;
import ee.schimke.composeai.simulator.AppProcesses;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivityManager;

/**
 * Robolectric's {@code ActivityManager} shadow, answering {@code getRunningAppProcesses()} for an
 * app of several processes ({@link AppProcesses}) with the ones running now: Robolectric's own list
 * gains an entry for the app each time an {@code ActivityManager} is made. And {@code
 * getDeviceConfigurationInfo()} names OpenGL ES 3.2, as a current phone's does: Robolectric's says
 * 0, which a game engine (Unity's player, libGDX) reads as no OpenGL ES at all. Added to the shadow
 * map by name, by {@code SimulatorSandbox}.
 */
@Implements(ActivityManager.class)
public class SimulatorShadowActivityManager extends ShadowActivityManager {

  @Implementation
  @Override
  protected List<ActivityManager.RunningAppProcessInfo> getRunningAppProcesses() {
    List<ActivityManager.RunningAppProcessInfo> processes = AppProcesses.runningProcesses();
    return processes != null ? processes : super.getRunningAppProcesses();
  }

  /** OpenGL ES 3.2, the version Java's and native OpenGL ES make contexts of (HostGl, egl.c). */
  static final int GL_ES_VERSION = 0x30002;

  @Implementation
  @Override
  protected ConfigurationInfo getDeviceConfigurationInfo() {
    ConfigurationInfo info = super.getDeviceConfigurationInfo();
    // One a test set (setDeviceConfigurationInfo) keeps its own.
    if (info != null && info.reqGlEsVersion == 0) info.reqGlEsVersion = GL_ES_VERSION;
    return info;
  }
}
