package ee.schimke.composeai.simulator.shadows;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import java.util.List;
import ee.schimke.composeai.simulator.AppSettings;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowNotificationManager;

/**
 * Robolectric's {@code NotificationManager}, with the app's settings ({@link AppSettings}): {@code
 * canUseFullScreenIntent} answered from them (the platform asks the notification service, which
 * Robolectric's stub answers {@code false} whatever was granted), and a channel the app creates
 * keeping the importance the user set for it. Added to the shadow map by {@code
 * SimulatorSandbox}.
 */
@Implements(value = NotificationManager.class)
public class SimulatorShadowNotificationManager extends ShadowNotificationManager {

  @Implementation(minSdk = 34)
  protected boolean canUseFullScreenIntent() {
    return AppSettings.canUseFullScreenIntent();
  }

  /** As Robolectric creates it, then with the importance the user set for it kept. */
  @Override
  @Implementation(minSdk = 26)
  protected void createNotificationChannel(NotificationChannel channel) {
    super.createNotificationChannel(channel);
    AppSettings.channelCreated(getNotificationChannel(channel.getId()));
  }

  @Override
  @Implementation(minSdk = 26)
  protected void createNotificationChannels(List<NotificationChannel> channels) {
    for (NotificationChannel channel : channels) createNotificationChannel(channel);
  }
}
