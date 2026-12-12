package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.Notification;
import android.graphics.Bitmap;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Another app's notification, as this app's shade holds it: a stand-in built from its post. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ForeignNotificationsTest {

  @Test
  public void aPlayersPostStandsInAsAPlayer() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    JSONObject image = image();
    JSONObject post =
        new JSONObject()
            .put("package", "com.example.music")
            .put("key", "1")
            .put("channel", new JSONObject().put("id", "playing"))
            .put("title", "Song")
            .put("text", "Artist")
            .put("largeIcon", image)
            .put("media", new JSONObject().put("compactActions", new JSONArray().put(1)))
            .put(
                "actions",
                new JSONArray()
                    .put(new JSONObject().put("title", "Previous").put("icon", image))
                    .put(new JSONObject().put("title", "Pause").put("icon", image)));
    Notification n = ForeignNotifications.standIn(app, post);
    assertTrue(n.extras.getString(Notification.EXTRA_TEMPLATE).endsWith("MediaStyle"));
    assertArrayEquals(new int[] {1}, n.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS));
    assertNotNull(n.getLargeIcon());
    assertEquals(2, NotificationStream.actions(n).size());
    assertNotNull(NotificationStream.actions(n).get(1).getIcon());
  }

  @Test
  public void anOrdinaryPostHasNoPlayerOrIcons() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    JSONObject post =
        new JSONObject()
            .put("package", "com.example.chat")
            .put("key", "2")
            .put("title", "Ada")
            .put("actions", new JSONArray().put(new JSONObject().put("title", "Reply")));
    Notification n = ForeignNotifications.standIn(app, post);
    assertNull(n.extras.getString(Notification.EXTRA_TEMPLATE));
    assertNull(n.getLargeIcon());
    assertNull(NotificationStream.actions(n).get(0).getIcon());
  }

  @Test
  public void aNodeNamesTheBridgedNotificationOverThisAppsOwnOfThatKey() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    android.app.NotificationManager manager =
        app.getSystemService(android.app.NotificationManager.class);
    manager.createNotificationChannel(
        new android.app.NotificationChannel(
            "chat", "Chat", android.app.NotificationManager.IMPORTANCE_DEFAULT));
    manager.notify(
        1,
        new Notification.Builder(app, "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Watch")
            .build());
    NotificationStream stream =
        new NotificationStream(app, new Navigator(app, Protocol.create()), Protocol.create());
    stream.cycle();
    // The paired phone's app, of the same package, posted the same key.
    stream.foreign(
        new JSONArray()
            .put(
                new JSONObject()
                    .put("package", app.getPackageName())
                    .put("key", "1")
                    .put("node", "phone-sim")
                    .put("shown", true)
                    .put("title", "Phone")));
    JSONObject named = new JSONObject().put("key", "1");
    assertNull(stream.item(named).foreign);
    NotificationStream.Item bridged = stream.item(named.put("node", "phone-sim"));
    assertNotNull(bridged.foreign);
    assertEquals("phone-sim", bridged.foreign.post.getString("node"));
  }

  private static JSONObject image() throws Exception {
    Bitmap bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(0xFF336699);
    return new JSONObject().put("width", 4).put("height", 4).put("png", DisplayLists.png(bitmap));
  }
}
