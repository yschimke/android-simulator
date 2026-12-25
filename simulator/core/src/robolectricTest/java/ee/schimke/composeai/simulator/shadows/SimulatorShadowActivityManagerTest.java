package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ConfigurationInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowActivityManager;

/**
 * The device's configuration names OpenGL ES 3.2, which a game engine checks before it asks EGL for
 * a context; one a test sets is kept.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowActivityManager.class})
public class SimulatorShadowActivityManagerTest {

  private static ActivityManager activityManager() {
    return (ActivityManager)
        RuntimeEnvironment.getApplication().getSystemService(Context.ACTIVITY_SERVICE);
  }

  @Test
  public void openGlEsIsVersionThreeTwo() {
    assertEquals(0x30002, activityManager().getDeviceConfigurationInfo().reqGlEsVersion);
  }

  @Test
  public void aSetConfigurationIsKept() {
    ConfigurationInfo set = new ConfigurationInfo();
    set.reqGlEsVersion = 0x20000;
    ((ShadowActivityManager) Shadow.extract(activityManager())).setDeviceConfigurationInfo(set);
    assertEquals(0x20000, activityManager().getDeviceConfigurationInfo().reqGlEsVersion);
  }
}
