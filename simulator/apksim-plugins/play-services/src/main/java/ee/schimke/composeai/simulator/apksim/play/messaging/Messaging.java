package ee.schimke.composeai.simulator.apksim.play.messaging;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;

import android.app.Application;
import android.content.ComponentName;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcel;
import android.os.RemoteException;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Firebase Cloud Messaging.
 *
 * <p>Play services is what gives an app its registration token and what a message comes through. Here the token is made
 * up, and messages come from the {@code push} command of apksim. Nothing reaches Google: a server cannot
 * send to the token.
 */
public final class Messaging {
  private static final String ACTION_REGISTER = "com.google.android.c2dm.intent.REGISTER";
  private static final String ACTION_CLIENT = "com.google.android.gms.cloudmessaging.service.START";
  private static final String PERMISSION_SEND = "com.google.android.c2dm.permission.SEND";
  private static final ComponentName MESSENGER =
      new ComponentName(GmsPackages.GMS, "com.google.android.gms.gcm.nts.SchedulerService");
  private static final ComponentName CLIENT =
      new ComponentName(GmsPackages.GMS, "com.google.android.gms.cloudmessaging.service.CloudMessagingService");

  // What the client's Messenger asks for
  private static final int WHAT_REGISTRATION = 1;
  private static final int WHAT_PROXIED_NOTIFICATION = 5;

  /**
   * The tokens given in this process, by sender. The client's statics and this last from test to test, while each
   * test's app has a data folder of its own, where the client's token is not.
   */
  private static final Map<String, String> given = new ConcurrentHashMap<>();

  private Messaging() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    GmsPackages.install(app, MESSENGER, ACTION_REGISTER);
    GmsPackages.install(app, CLIENT, ACTION_CLIENT);
    // The client's sign that Play services is there: before Android 8 it was asked through this.
    GmsPackages.grant(app, PERMISSION_SEND);
    context.addBoundService(MESSENGER, i -> i != null && ACTION_REGISTER.equals(i.getAction()),
        i -> new Messenger(new Handler(Looper.getMainLooper(), m -> answer(app, m))).getBinder());
    context.addBoundService(
        CLIENT, i -> i != null && ACTION_CLIENT.equals(i.getAction()), i -> new Service());
  }

  /** The token that the client keeps in the app's data for {@code sender}, as "SUBTYPE|T|SENDER|*"; null for none. */
  private static String kept(Application app, String sender) {
    for (Map.Entry<String, ?> kept : app.getSharedPreferences("com.google.android.gms.appid", 0).getAll().entrySet()) {
      String[] key = kept.getKey().split("\\|");
      if (key.length != 4 || !key[1].equals("T") || !key[2].equals(sender)) continue;
      try {
        return new JSONObject(String.valueOf(kept.getValue())).getString("token");
      } catch (JSONException e) {
        // Not a client's of today.
      }
    }
    return null;
  }

  /** A request of the client's: arg1 is its number, "data" what it asks, and "oneWay" that no answer is awaited. */
  private static boolean answer(Application app, Message m) {
    if (m.replyTo == null) return true;
    Bundle request = m.getData().getBundle("data");
    Bundle reply = new Bundle();
    if (m.getData().getBoolean("oneWay")) {
      reply.putBoolean("ack", true);
    } else if (m.what == WHAT_REGISTRATION && request != null) {
      reply.putBundle("data", register(app, request));
    } else if (m.what == WHAT_PROXIED_NOTIFICATION) {
      reply.putBundle("data", new Bundle());
    } else {
      reply.putBoolean("unsupported", true);
    }
    Message answer = Message.obtain();
    answer.what = m.what;
    answer.arg1 = m.arg1;
    answer.setData(reply);
    try {
      m.replyTo.send(answer);
    } catch (RemoteException gone) {
      // Nobody waits for it any more.
    }
    return true;
  }

  private static Bundle register(Application app, Bundle request) {
    Bundle answer = new Bundle();
    String topic = request.getString("gcm.topic");
    if (request.containsKey("delete")) {
      if (topic == null) given.remove(request.getString("sender", ""));
      answer.putString("unregistered", app.getPackageName());
    } else if (topic != null) {
      answer.putString("registration_id", topic);
    } else {
      // Asked again without having deleted it, a week later or after an update, the app gets the same one.
      String installation = request.getString("appid", "apksim");
      String sender = request.getString("sender", "");
      String token = given.get(sender);
      if (token == null) token = kept(app, sender);
      if (token == null || !token.startsWith(installation + ":")) token = installation + ":APA91b" + made();
      given.put(sender, token);
      answer.putString("registration_id", token);
    }
    return answer;
  }

  /** As long as the end of a real one. */
  private static String made() {
    byte[] bytes = new byte[100];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** ICloudMessagingService, which an app asks for its installation id to be its registration. */
  private static final class Service extends GmsBinder {
    private static final String REGISTER_CALLBACK = "com.google.android.gms.cloudmessaging.internal.IRegisterCallback";
    private static final int TX_REGISTER = 1;
    private static final int TX_UNREGISTER = 2;

    Service() {
      super("com.google.android.gms.cloudmessaging.internal.ICloudMessagingService", List.of("register", "unregister"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
      IBinder callback = data.readStrongBinder();
      SafeParcels.Fields request = readArgument(data);
      switch (code) {
        case TX_REGISTER -> {
          String name = "projects/" + request.string(1) + "/registrations/" + request.string(4);
          send(callback, REGISTER_CALLBACK, 1, p -> {
            p.writeInt(1);
            writeStatus(p, STATUS_SUCCESS, null, null);
            p.writeString(name);
            p.writeInt(0);
          });
        }
        case TX_UNREGISTER -> sendStatus(callback, STATUS_SUCCESS, null);
        default -> {
          return false;
        }
      }
      return true;
    }
  }
}
