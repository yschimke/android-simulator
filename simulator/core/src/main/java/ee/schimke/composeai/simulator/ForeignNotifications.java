package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import java.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Another app's notification as this app's system UI handles it: a stand-in {@link Notification}
 * built from the app's {@code notificationPost} ({@code sim-sysui/1}), with its title, text, icon,
 * flags and actions. The shade replays the owner's own drawing of it where the post has one ({@code
 * views}); the stand-in is what it inflates otherwise, and what the bar's icon, the card's swipe and
 * the reply field read.
 *
 * <p>Its intents are this app's placeholders, never sent: the shade's tap or action on another
 * app's notification goes through the world to its owner ({@link NotificationStream#tap}).
 */
final class ForeignNotifications {

  private ForeignNotifications() {}

  static Notification standIn(Application app, JSONObject post) {
    JSONObject channel = post.optJSONObject("channel");
    String channelId = channel == null ? null : channel.optString("id", null);
    Notification.Builder builder =
        new Notification.Builder(app, channelId == null ? "foreign" : channelId)
            .setContentTitle(string(post, "title"))
            .setContentText(string(post, "text"))
            .setSubText(string(post, "subText"))
            .setWhen(post.optLong("when", post.optLong("postTime")))
            .setShowWhen(true)
            .setOngoing(post.optBoolean("ongoing"))
            .setAutoCancel(post.optBoolean("autoCancel"))
            .setOnlyAlertOnce(post.optBoolean("onlyAlertOnce"))
            .setCategory(string(post, "category"))
            .setSmallIcon(icon(post.optJSONObject("smallIcon")));
    String bigText = string(post, "bigText");
    if (bigText != null) builder.setStyle(new Notification.BigTextStyle().bigText(bigText));
    JSONObject large = post.optJSONObject("largeIcon");
    if (large != null) builder.setLargeIcon(icon(large));
    JSONObject media = post.optJSONObject("media");
    if (media != null) {
      // A player: the shade draws it as one, from the title, art and the actions' icons.
      JSONArray compact = media.optJSONArray("compactActions");
      int[] shown = new int[compact == null ? 0 : compact.length()];
      for (int i = 0; i < shown.length; i++) shown[i] = compact.optInt(i);
      builder.setStyle(new Notification.MediaStyle().setShowActionsInCompactView(shown));
    }
    String key = post.optString("package") + "/" + post.optString("key");
    if (!post.isNull("contentIntent") && post.has("contentIntent")) {
      builder.setContentIntent(placeholder(app, key, -1));
    }
    // A phone's post bridged to a watch: the watch shows its WearableExtender actions instead.
    JSONArray actions =
        new NotificationStream.Foreign(post).wearable()
            ? post.optJSONArray("wearableActions")
            : post.optJSONArray("actions");
    if (actions != null) {
      for (int i = 0; i < actions.length(); i++) {
        JSONObject action = actions.optJSONObject(i);
        if (action == null) continue;
        Notification.Action.Builder a =
            new Notification.Action.Builder(
                action.has("icon") ? icon(action.optJSONObject("icon")) : null,
                string(action, "title"),
                placeholder(app, key, i));
        JSONArray inputs = action.optJSONArray("remoteInputs");
        if (inputs != null) {
          for (int j = 0; j < inputs.length(); j++) {
            JSONObject input = inputs.optJSONObject(j);
            if (input == null) continue;
            RemoteInput.Builder r =
                new RemoteInput.Builder(input.optString("key", "reply"))
                    .setLabel(string(input, "label"))
                    .setAllowFreeFormInput(input.optBoolean("freeForm", true));
            JSONArray choices = input.optJSONArray("choices");
            if (choices != null && choices.length() > 0) {
              CharSequence[] options = new CharSequence[choices.length()];
              for (int k = 0; k < options.length; k++) options[k] = choices.optString(k);
              r.setChoices(options);
            }
            a.addRemoteInput(r.build());
          }
        }
        builder.addAction(a.build());
      }
    }
    return builder.build();
  }

  /**
   * An intent of this app's that stands for one of the owner's: distinct per notification and
   * action, so the shade can tell which was pressed. It is never sent.
   */
  private static PendingIntent placeholder(Application app, String key, int action) {
    Intent intent =
        new Intent("ee.schimke.composeai.simulator.FOREIGN_NOTIFICATION")
            .setPackage(app.getPackageName())
            .putExtra("key", key)
            .putExtra("action", action)
            .setIdentifier(key + "#" + action);
    return PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE);
  }

  private static Icon icon(JSONObject image) {
    if (image != null) {
      try {
        byte[] png = Base64.getDecoder().decode(image.getString("png"));
        Bitmap bitmap = BitmapFactory.decodeByteArray(png, 0, png.length);
        if (bitmap != null) return Icon.createWithBitmap(bitmap);
      } catch (Exception e) {
        // A post with a broken icon still shows: the default icon instead.
      }
    }
    return Icon.createWithResource("android", android.R.drawable.sym_def_app_icon);
  }

  private static String string(JSONObject json, String name) {
    return json.isNull(name) ? null : json.optString(name, null);
  }
}
