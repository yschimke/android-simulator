package ee.schimke.composeai.simulator.apksim.play.messaging;

import android.app.Application;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The {@code fcm} command: a Firebase Cloud Messaging message, delivered as Play services does it, by a broadcast to the
 * app's FCM receiver (FirebaseInstanceIdReceiver), which passes it to the app's FirebaseMessagingService. apksim has a
 * {@code push} of its own for an app without this plugin: data and a notification, and no token.
 */
final class FcmMessages {
  private static final String USAGE = "usage: fcm key=value... | fcm {json} | fcm token";
  private static final List<String> PRIORITIES =
      List.of("PRIORITY_MIN", "PRIORITY_LOW", "PRIORITY_DEFAULT", "PRIORITY_HIGH", "PRIORITY_MAX");
  private static final List<String> VISIBILITIES = List.of("SECRET", "PRIVATE", "PUBLIC");

  private FcmMessages() {}

  static String command(Application app, String spec) {
    if (spec.trim().equals("token")) {
      String token = registration(app, null)[1];
      return token == null ? "none" : token;
    }
    Intent intent = new Intent("com.google.android.c2dm.intent.RECEIVE").setPackage(app.getPackageName());
    Map<String, String> data;
    try {
      data = spec.trim().startsWith("{") ? message(new JSONObject(spec), intent) : pairs(spec);
    } catch (JSONException e) {
      return "error: bad JSON: " + e.getMessage();
    }
    if (data.isEmpty() && !intent.hasExtra("gcm.n.e")) return USAGE;
    data.forEach(intent::putExtra);
    intent.putExtra("google.message_id", "apksim-" + System.nanoTime());
    intent.putExtra("google.sent_time", System.currentTimeMillis());
    if (!intent.hasExtra("from")) {
      String sender = registration(app, null)[0];
      intent.putExtra("from", sender == null ? "apksim" : sender);
    }
    List<ResolveInfo> handlers = app.getPackageManager().queryBroadcastReceivers(intent, 0);
    if (handlers.isEmpty()) return "error: the app has no FCM receiver (com.google.android.c2dm.intent.RECEIVE)";
    intent.setClassName(app.getPackageName(), handlers.get(0).activityInfo.name);
    app.sendBroadcast(intent);
    return "pushed through " + handlers.get(0).activityInfo.name + ": " + data;
  }

  private static Map<String, String> pairs(String spec) {
    Map<String, String> data = new LinkedHashMap<>();
    for (String pair : spec.trim().split("\\s+(?=[\\w.-]+=)")) {
      int eq = pair.indexOf('=');
      if (eq > 0) data.put(pair.substring(0, eq), pair.substring(eq + 1));
    }
    return data;
  }

  /**
   * A message as the server's send call has it (`{"message": {"notification", "data", "android", "topic"}}`, or what is
   * in "message" alone); an object with none of these is the data itself. Fills {@code intent} with all but the data.
   */
  private static Map<String, String> message(JSONObject json, Intent intent) throws JSONException {
    JSONObject message = json.optJSONObject("message") != null ? json.getJSONObject("message") : json;
    Map<String, String> data = new LinkedHashMap<>();
    if (message == json && !json.has("data") && !json.has("notification") && !json.has("android")
        && !json.has("topic")) {
      for (String key : keys(message)) data.put(key, message.getString(key));
      return data;
    }
    JSONObject android = object(message, "android");
    JSONObject values = object(android.isNull("data") ? message : android, "data");
    for (String key : keys(values)) data.put(key, values.getString(key));
    JSONObject common = object(message, "notification");
    for (JSONObject notification : List.of(common, object(android, "notification"))) {
      for (String key : keys(notification)) {
        // How FCM carries a notification message to the app.
        intent.putExtra("gcm.n.e", "1");
        intent.putExtra("gcm.n." + (key.equals("channel_id") ? "android_channel_id" : key), value(key, notification));
      }
    }
    String priority = android.optString("priority", intent.hasExtra("gcm.n.e") ? "high" : "normal").toLowerCase(Locale.ROOT);
    intent.putExtra("google.original_priority", priority);
    intent.putExtra("google.delivered_priority", priority);
    if (android.has("collapse_key")) intent.putExtra("collapse_key", android.getString("collapse_key"));
    if (android.has("ttl")) intent.putExtra("google.ttl", (int) (millis(android.getString("ttl")) / 1000));
    if (message.has("topic")) intent.putExtra("from", "/topics/" + message.getString("topic"));
    return data;
  }

  /** What the server makes of a notification's field for the device: Android's numbers, and milliseconds. */
  private static String value(String key, JSONObject notification) throws JSONException {
    String value = notification.getString(key);
    switch (key) {
      case "notification_priority", "visibility" -> {
        boolean priority = !key.equals("visibility");
        int at = (priority ? PRIORITIES : VISIBILITIES).indexOf(value);
        return at < 0 ? value : String.valueOf(at - (priority ? 2 : 1));
      }
      case "event_time" -> {
        try {
          return String.valueOf(Instant.parse(value).toEpochMilli());
        } catch (DateTimeParseException e) {
          return value;
        }
      }
      case "vibrate_timings" -> {
        JSONArray given = notification.getJSONArray(key);
        JSONArray out = new JSONArray();
        for (int i = 0; i < given.length(); i++) out.put(millis(given.getString(i)));
        return out.toString();
      }
      case "light_settings" -> {
        if (notification.optJSONObject(key) == null) return value;
        JSONObject light = notification.getJSONObject(key);
        JSONObject color = object(light, "color");
        String rgb = String.format(Locale.ROOT, "#%02x%02x%02x", part(color, "red"), part(color, "green"), part(color, "blue"));
        return new JSONArray().put(rgb).put(millis(light.optString("light_on_duration", "0s")))
            .put(millis(light.optString("light_off_duration", "0s"))).toString();
      }
      default -> {
        return value;
      }
    }
  }

  private static int part(JSONObject color, String key) {
    return (int) Math.round(Math.max(0, Math.min(1, color.optDouble(key, 0))) * 255);
  }

  /** A duration of the send call's, "3.5s"; a plain number is milliseconds already, as the device gets them. */
  private static long millis(String duration) throws JSONException {
    try {
      if (!duration.endsWith("s")) return Long.parseLong(duration);
      return Math.round(Double.parseDouble(duration.substring(0, duration.length() - 1)) * 1000);
    } catch (NumberFormatException e) {
      throw new JSONException("not a duration such as \"60s\": " + duration);
    }
  }

  private static JSONObject object(JSONObject in, String key) throws JSONException {
    return in.isNull(key) ? new JSONObject() : in.getJSONObject(key);
  }

  private static List<String> keys(JSONObject o) {
    List<String> out = new ArrayList<>();
    for (Iterator<String> i = o.keys(); i.hasNext(); ) out.add(i.next());
    return out;
  }

  /**
   * The sender and token the Firebase client keeps in the app's data, as "SUBTYPE|T|SENDER|*"; nulls when it has none.
   * With {@code sender} null, the default FirebaseApp's, whose subtype is empty.
   */
  static String[] registration(Application app, String sender) {
    for (Map.Entry<String, ?> kept : app.getSharedPreferences("com.google.android.gms.appid", 0).getAll().entrySet()) {
      String[] key = kept.getKey().split("\\|");
      if (key.length != 4 || !key[1].equals("T") || !(sender == null ? key[0].isEmpty() : sender.equals(key[2]))) continue;
      try {
        return new String[] {key[2], new JSONObject(String.valueOf(kept.getValue())).getString("token")};
      } catch (JSONException e) {
        // Not a client's of today.
      }
    }
    return new String[2];
  }
}
