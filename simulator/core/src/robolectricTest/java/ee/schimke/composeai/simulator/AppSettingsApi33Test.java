package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowNotificationManager;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The app's settings on a platform older than some of their app ops: {@code
 * android:use_full_screen_intent} is API 34, so on API 33 an app starts and its settings change
 * without it.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 33, shadows = SimulatorShadowNotificationManager.class)
public class AppSettingsApi33Test {

  @Test
  public void installAndEverySettingWorkWithoutTheNewerAppOps() {
    Application app = RuntimeEnvironment.getApplication();
    AppSettings.install(app);
    List<android.content.Intent> broadcasts = new ArrayList<>();
    AppSettings settings = new AppSettings(app, Protocol.create(), broadcasts::add);

    for (AppSettings.Setting setting : AppSettings.Setting.values()) settings.set(setting, true);
    for (AppSettings.Setting setting : AppSettings.Setting.values()) {
      assertTrue(setting.id, settings.read(setting));
    }
    for (AppSettings.Setting setting : AppSettings.Setting.values()) settings.set(setting, false);
    assertFalse(settings.read(AppSettings.Setting.OVERLAY));
  }
}
