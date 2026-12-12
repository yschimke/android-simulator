package ee.schimke.composeai.simulator.shadows;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import java.util.List;
import android.content.pm.PackageManager;
import android.os.Build;
import ee.schimke.composeai.simulator.AppSettings;
import ee.schimke.composeai.simulator.Permissions;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowNotificationManager;

/**
 * Robolectric's {@code NotificationManager}, with the app's settings ({@link AppSettings}): {@code
 * canUseFullScreenIntent} answered from them (the platform asks the notification service, which
 * Robolectric's stub answers {@code false} whatever was granted), and a channel the app creates
 * keeping the importance the user set for it, and {@code areNotificationsEnabled} false while
 * {@code POST_NOTIFICATIONS} is denied, as on a device from Android 13 (an app that checks it
 * before asking would otherwise never ask). Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(value = NotificationManager.class)
public class SimulatorShadowNotificationManager extends ShadowNotificationManager {

  /**
   * The app's notifications setting and, from Android 13 for an app targeting it, its {@code
   * POST_NOTIFICATIONS} grant: a device answers {@code false} until the app is granted it.
   */
  @Override
  @Implementation(minSdk = 24)
  protected boolean areNotificationsEnabled() {
    return super.areNotificationsEnabled() && postNotificationsGranted();
  }

  /** The app's notifications setting alone, whatever its {@code POST_NOTIFICATIONS} grant. */
  public boolean settingEnabled() {
    return super.areNotificationsEnabled();
  }

  private static boolean postNotificationsGranted() {
    if (Build.VERSION.SDK_INT < 33) return true;
    android.app.Application app = RuntimeEnvironment.getApplication();
    if (app == null || Permissions.targetSdk(app) < 33) return true;
    return app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
        == PackageManager.PERMISSION_GRANTED;
  }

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
