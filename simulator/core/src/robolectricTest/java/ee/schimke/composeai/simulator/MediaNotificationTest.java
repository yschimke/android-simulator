package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.Notification;
import android.media.session.MediaSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** A media session's notification is the one Android 13 shows without POST_NOTIFICATIONS. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class MediaNotificationTest {

  @Test
  public void aMediaStyleWithItsSessionIsAMediaSessionsNotification() {
    Application app = RuntimeEnvironment.getApplication();
    MediaSession session = new MediaSession(app, "player");
    Notification player =
        new Notification.Builder(app, "playing")
            .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()))
            .build();
    assertTrue(NotificationStream.isMediaSession(player));
    Notification plain =
        new Notification.Builder(app, "playing")
            .setStyle(new Notification.MediaStyle())
            .setContentTitle("No session")
            .build();
    assertFalse(NotificationStream.isMediaSession(plain));
    session.release();
  }
}
