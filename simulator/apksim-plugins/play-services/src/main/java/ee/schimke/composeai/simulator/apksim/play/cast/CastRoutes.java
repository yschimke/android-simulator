package ee.schimke.composeai.simulator.apksim.play.cast;

import android.app.Application;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Play services' provider of routes (MediaRouteProviderService), by which the receivers are in the androidx
 * {@code MediaRouter} of an app that looks for them: for its MediaRouteButton, its chooser dialog and its own lists.
 * The protocol is androidx's MediaRouteProviderProtocol.
 */
final class CastRoutes extends Handler {
  static final String ACTION = "android.media.MediaRouteProviderService";
  private static final String CATEGORY = "com.google.android.gms.cast.CATEGORY_CAST";
  private static final int VOLUME_STEPS = 20;

  private static final class Client {
    final Messenger to;
    Bundle request;  // null while it does not look
    final Map<Integer, String> controllers = new HashMap<>();  // the receivers it controls

    Client(Messenger to) {
      this.to = to;
    }
  }

  private final Map<IBinder, Client> clients = new LinkedHashMap<>();
  private final Messenger here = new Messenger(this);
  private Application app;

  CastRoutes() {
    super(Looper.getMainLooper());
  }

  /** For the next test too: the app's MediaRouter lives on, with its connection to this. */
  void serve(Application app) {
    this.app = app;
  }

  IBinder binder() {
    return here.getBinder();
  }

  @Override
  public void handleMessage(Message m) {
    if (m.replyTo == null) return;
    Client c = clients.get(m.replyTo.getBinder());
    if (m.what == 1) {  // CLIENT_MSG_REGISTER
      c = new Client(m.replyTo);
      clients.put(m.replyTo.getBinder(), c);
      send(c, 2, m.arg1, 2, descriptor(c));  // SERVICE_MSG_REGISTERED, by a service without groups
      return;
    }
    if (c == null) return;
    Bundle data = m.peekData();
    CastReceiver on = Cast.receiver(c.controllers.getOrDefault(m.arg2, ""));
    boolean done = true;
    switch (m.what) {
      case 2 -> clients.remove(m.replyTo.getBinder());  // unregister
      case 3 -> {  // create a controller
        String id = data == null ? null : data.getString("routeId");
        if (id != null) c.controllers.put(m.arg2, id);
        done = Cast.receiver(id) != null;
      }
      case 4 -> c.controllers.remove(m.arg2);
      case 5, 6 -> {}  // select and unselect: the session hears of it from the app's MediaRouter
      case 7 -> {  // set the volume
        if (on != null && data != null) on.volume(data.getInt("volume") / (double) VOLUME_STEPS, on.muted());
      }
      case 8 -> {  // change it
        if (on != null && data != null) on.volume(on.volume() + data.getInt("volume") / (double) VOLUME_STEPS, on.muted());
      }
      case 10 -> {  // what it looks for
        c.request = (Bundle) m.obj;
        send(c, 5, 0, 0, descriptor(c));
      }
      default -> done = false;
    }
    if (m.arg1 == 0) return;
    if (m.what == 9) {
      send(c, 4, m.arg1, 0, null);  // no remote playback requests
    } else {
      send(c, done ? 1 : 0, m.arg1, 0, null);
    }
  }

  private void send(Client c, int what, int request, int arg, Bundle about) {
    Message m = Message.obtain(null, what, request, arg, about);
    try {
      c.to.send(m);
    } catch (RemoteException gone) {
      clients.remove(c.to.getBinder());
    }
  }

  void publish() {
    for (Client c : List.copyOf(clients.values())) send(c, 5, 0, 0, descriptor(c));  // SERVICE_MSG_DESCRIPTOR_CHANGED
  }

  /** A MediaRouteProviderDescriptor: the receivers, each running every receiver app that the client looks for. */
  private Bundle descriptor(Client c) {
    Set<String> categories = new TreeSet<>();
    Bundle selector = c.request == null ? null : c.request.getBundle("selector");
    List<String> wanted = selector == null ? null : selector.getStringArrayList("controlCategories");
    if (wanted != null) {
      for (String w : wanted) {
        if (w.equals(CATEGORY) || w.startsWith(CATEGORY + "/")) categories.add(w);
      }
    }
    ArrayList<Bundle> routes = new ArrayList<>();
    if (!categories.isEmpty()) {
      categories.add(CATEGORY);
      for (CastReceiver r : Cast.receivers()) routes.add(route(r, categories));
    }
    Bundle all = new Bundle();
    all.putParcelableArrayList("routes", routes);
    return all;
  }

  private Bundle route(CastReceiver r, Set<String> categories) {
    IntentFilter filter = new IntentFilter();
    categories.forEach(filter::addCategory);
    int connection = r.connection();
    Bundle b = new Bundle();
    b.putString("id", r.id);
    b.putString("name", r.name);
    b.putString("status", r.app() == null ? "Chromecast" : r.player().says());
    b.putBoolean("enabled", true);
    b.putBoolean("connecting", connection == 1);
    b.putInt("connectionState", connection);
    b.putBoolean("canDisconnect", connection != 0);
    b.putParcelableArrayList("controlFilters", new ArrayList<>(List.of(filter)));
    b.putInt("playbackType", 1);  // remote
    b.putInt("playbackStream", 3);
    b.putInt("deviceType", 1);  // a TV
    b.putInt("volume", (int) Math.round(r.volume() * VOLUME_STEPS));
    b.putInt("volumeMax", VOLUME_STEPS);
    b.putInt("volumeHandling", 1);  // variable
    b.putBundle("extras", extras(r));
    return b;
  }

  private Bundle extras(CastReceiver r) {
    Bundle extras = new Bundle();
    try {
      extras.putParcelable("com.google.android.gms.cast.EXTRA_CAST_DEVICE",
          SafeParcels.clientObject(app, "com.google.android.gms.cast.CastDevice", r::write));
    } catch (IllegalStateException e) {
      // An app with routes but without the client.
    }
    return extras;
  }
}
