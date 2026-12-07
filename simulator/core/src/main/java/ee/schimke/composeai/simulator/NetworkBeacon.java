package ee.schimke.composeai.simulator;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A device's network on the Data Layer hub when its app cannot join the Data Layer itself (it has
 * no Play services Wearable, so {@code DataLayer} does not load): the device is still paired, and a
 * watch on {@code bluetooth} still reaches the internet through its phone. It joins the hub with a
 * {@code hello} marked {@code beacon}, which the other devices' Data Layer takes for the device's
 * network only, never for a Wearable node an app could see, and tells them whenever its internet
 * comes or goes; it hears theirs in their {@code hello} and {@code network} frames, and their
 * leaving in the hub's {@code bye}.
 */
public final class NetworkBeacon {

  private final String localId;
  private final String packageName;
  /** The apps each peer node has on the hub: its network goes when the last of them leaves. */
  private final java.util.Map<String, java.util.Set<String>> peers = new java.util.HashMap<>();
  private final Handler main = new Handler(Looper.getMainLooper());
  private volatile DataLayerLink link;
  private volatile String shared;

  private NetworkBeacon(Application app) {
    packageName = app.getPackageName();
    localId = System.getProperty(DataLayerLink.NODE_PROPERTY, "sim-" + packageName);
  }

  /** Joins the hub of a paired launch; does nothing in agent mode or unpaired. */
  public static void start(Application app) {
    String hub = System.getProperty(DataLayerLink.HUB_PROPERTY);
    if (hub == null || DataLayerLink.agent()) return;
    NetworkBeacon beacon = new NetworkBeacon(app);
    try {
      beacon.link = DataLayerLink.connect(hub, beacon::receive, beacon::closed);
    } catch (java.io.IOException | RuntimeException e) {
      System.err.println("datalayer: the network beacon cannot reach the hub at " + hub + ": " + e);
      return;
    }
    beacon.send(beacon.frame("hello").put("reply", false));
    NetworkSim.addListener(beacon::share);
  }

  private static String network() {
    return NetworkSim.sharesInternet() + "/" + NetworkSim.sharesBluetooth();
  }

  private Protocol.Json frame(String type) {
    shared = network();
    return new Protocol.Json()
        .put("type", type)
        .put("from", localId)
        .put("package", packageName)
        .put("beacon", true)
        .put("internet", NetworkSim.sharesInternet())
        .put("bluetooth", NetworkSim.sharesBluetooth());
  }

  private void share() {
    if (network().equals(shared)) return;
    send(frame("network"));
  }

  private void send(Protocol.Json frame) {
    DataLayerLink wire = link;
    if (wire != null) wire.send(frame.object().toString());
  }

  private void receive(String text) {
    JSONObject frame;
    try {
      frame = new JSONObject(text);
    } catch (JSONException e) {
      return;
    }
    String from = frame.optString("from");
    Object to = frame.opt("to");
    if (from.isEmpty() || from.equals(localId) || (to instanceof String && !to.equals(localId))) {
      return;
    }
    switch (frame.optString("type")) {
      case "hello":
        if (!frame.optBoolean("reply")) send(frame("hello").put("reply", true).put("to", from));
        synchronized (peers) {
          peers.computeIfAbsent(from, k -> new java.util.HashSet<>()).add(frame.optString("package"));
        }
        // fall through: a hello carries the peer's network.
      case "network":
        main.post(() -> NetworkSim.peerFrame(from, frame));
        break;
      case "bye":
        boolean gone;
        synchronized (peers) {
          java.util.Set<String> apps = peers.get(from);
          if (apps != null && frame.has("package")) apps.remove(frame.optString("package"));
          gone = apps == null || apps.isEmpty() || !frame.has("package");
          if (gone) peers.remove(from);
        }
        if (gone) main.post(() -> NetworkSim.peerNetwork(from, null));
        break;
      default:
        // An app's frame: no app here takes it.
    }
  }

  private void closed() {
    synchronized (peers) {
      peers.clear();
    }
    main.post(NetworkSim::forgetPeers);
  }
}
