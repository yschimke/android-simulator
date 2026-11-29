package ee.schimke.composeai.simulator.shadows;

import android.app.NotificationManager;
import ee.schimke.composeai.simulator.AppSettings;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowNotificationManager;

/**
 * Robolectric's {@code NotificationManager}, with {@code canUseFullScreenIntent} answered from the
 * app's settings ({@link AppSettings}): the platform asks the notification service, which
 * Robolectric's stub answers {@code false} whatever was granted. Added to the shadow map by {@code
 * SimulatorSandbox}.
 */
@Implements(value = NotificationManager.class)
public class SimulatorShadowNotificationManager extends ShadowNotificationManager {

  @Implementation(minSdk = 34)
  protected boolean canUseFullScreenIntent() {
    return AppSettings.canUseFullScreenIntent();
  }
}
