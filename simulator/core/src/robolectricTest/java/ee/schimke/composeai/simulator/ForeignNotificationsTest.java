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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Another app's notification, as this app's shade holds it: a stand-in built from its post. */
@ExtendWith(RobolectricExtension.class)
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

  @Test
  public void aWatchShowsAndPressesABridgedPostsWearableActions() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    android.app.NotificationManager manager =
        app.getSystemService(android.app.NotificationManager.class);
    manager.createNotificationChannel(
        new android.app.NotificationChannel(
            "chat", "Chat", android.app.NotificationManager.IMPORTANCE_DEFAULT));
    android.app.PendingIntent phone =
        android.app.PendingIntent.getBroadcast(
            app, 1, new android.content.Intent("PHONE"), android.app.PendingIntent.FLAG_IMMUTABLE);
    android.app.PendingIntent watch =
        android.app.PendingIntent.getBroadcast(
            app, 2, new android.content.Intent("WATCH"), android.app.PendingIntent.FLAG_IMMUTABLE);
    manager.notify(
        3,
        new Notification.Builder(app, "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Ada")
            .addAction(new Notification.Action.Builder(null, "Open on phone", phone).build())
            .extend(
                new Notification.WearableExtender()
                    .addAction(new Notification.Action.Builder(null, "Like", watch).build()))
            .build());
    NotificationStream stream =
        new NotificationStream(app, new Navigator(app, Protocol.create()), Protocol.create());
    stream.cycle();
    NotificationStream.Item item = stream.item(new JSONObject().put("key", "3"));

    // On the phone, its post has both lists.
    JSONObject post = stream.describe(item, null);
    assertEquals("Open on phone", post.getJSONArray("actions").getJSONObject(0).getString("title"));
    assertEquals("Like", post.getJSONArray("wearableActions").getJSONObject(0).getString("title"));
    // The phone's app presses the one the watch's act names.
    assertEquals("Like", stream.action(item, 0, null, true).getString("action"));
    assertEquals("Open on phone", stream.action(item, 0, null, false).getString("action"));

    // Bridged to a watch, the stand-in has the wearable ones, and its acts say so.
    post.put("node", "phone-sim").put("shown", true);
    String before = System.getProperty(FormFactor.PROPERTY);
    System.setProperty(FormFactor.PROPERTY, "wear");
    try {
      assertTrue(new NotificationStream.Foreign(post).wearable());
      Notification standIn = ForeignNotifications.standIn(app, post);
      assertEquals(1, standIn.actions.length);
      assertEquals("Like", standIn.actions[0].title.toString());
    } finally {
      if (before == null) System.clearProperty(FormFactor.PROPERTY);
      else System.setProperty(FormFactor.PROPERTY, before);
    }
    // A phone never shows another's wearable actions.
    assertTrue(!new NotificationStream.Foreign(post).wearable());
  }

  private static JSONObject image() throws Exception {
    Bitmap bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(0xFF336699);
    return new JSONObject().put("width", 4).put("height", 4).put("png", DisplayLists.png(bitmap));
  }
}
