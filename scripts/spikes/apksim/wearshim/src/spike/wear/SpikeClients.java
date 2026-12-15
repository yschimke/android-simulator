package spike.wear;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.util.Log;
import com.google.android.gms.common.api.GoogleApi;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.MessageClient;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.NodeClient;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/**
 * The spike's Data Layer: one hub connection per process speaking wear-datalayer/1 frames
 * (hello, message) over sim-transport/1 framing. Enough for the datalayer sample pair.
 */
public final class SpikeClients {
  static final String T = "SPIKE-WEAR";
  static volatile Bus bus;

  static synchronized Bus bus(Context c) {
    if (bus == null) bus = new Bus(c.getApplicationContext());
    return bus;
  }

  /**
   * What GoogleApiManager builds for our Wearable.API: connected, needing no Play services, doing
   * nothing. Our clients answer every call themselves and never queue work on it.
   */
  public static com.google.android.gms.common.api.Api.Client inertClient() {
    Class<?> c = com.google.android.gms.common.api.Api.Client.class;
    return (com.google.android.gms.common.api.Api.Client) java.lang.reflect.Proxy.newProxyInstance(
        c.getClassLoader(), new Class<?>[] {c}, (p, m, a) -> {
          Class<?> r = m.getReturnType();
          switch (m.getName()) {
            case "isConnected": return true;
            case "requiresGooglePlayServices": return false;
            case "requiresSignIn": return false;
            case "getRequiredFeatures": case "getAvailableFeatures":
              return java.lang.reflect.Array.newInstance(r.getComponentType(), 0);
            case "toString": return "apksim-spike inert Wearable client";
            case "hashCode": return System.identityHashCode(p);
            case "equals": return p == a[0];
            default:
          }
          if (r == boolean.class) return false;
          if (r == int.class) return 0;
          if (r == long.class) return 0L;
          if (m.getName().equals("connect") && a != null && a.length == 1) {
            // BaseGmsClient.ConnectionProgressReportCallbacks: report success.
            for (java.lang.reflect.Method cb : a[0].getClass().getMethods())
              if (cb.getName().equals("onReportServiceBinding")) {
                cb.setAccessible(true);
                cb.invoke(a[0], new com.google.android.gms.common.ConnectionResult(0));
              }
          }
          return null;
        });
  }

  public static MessageClient messages(Context c) { return new Messages(c, bus(c)); }
  public static NodeClient nodes(Context c) { return new Nodes(c, bus(c)); }

  static String sysprop(String k, String d) {
    try {
      String v = (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, k);
      return v == null || v.isEmpty() ? d : v;
    } catch (Throwable e) {
      return d;
    }
  }

  static final class Bus {
    final String pkg, node, name;
    final Map<String, String> peers = new ConcurrentHashMap<>();
    final List<MessageClient.OnMessageReceivedListener> listeners = new CopyOnWriteArrayList<>();
    final Handler main = new Handler(Looper.getMainLooper());
    final AtomicInteger ids = new AtomicInteger(1);
    volatile DataOutputStream out;

    Bus(Context app) {
      pkg = app.getPackageName();
      node = sysprop("spike.node", "apksim-" + pkg);
      name = sysprop("spike.name", "apksim");
      String hub = sysprop("spike.hub", null);
      Log.i(T, "Data Layer shim for " + pkg + " as node " + node + ", hub " + hub);
      if (hub != null) new Thread(() -> run(hub), "spike-wear-hub").start();
    }

    void run(String hub) {
      try {
        int colon = hub.lastIndexOf(':');
        FileDescriptor fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0);
        Os.connect(fd, InetAddress.getByName(hub.substring(0, colon)), Integer.parseInt(hub.substring(colon + 1)));
        out = new DataOutputStream(new FileOutputStream(fd));
        send(hello(null, false));
        DataInputStream in = new DataInputStream(new FileInputStream(fd));
        while (true) {
          byte[] b = new byte[in.readInt()];
          in.readFully(b);
          JSONObject f = new JSONObject(new String(b, StandardCharsets.UTF_8));
          String to = f.optString("to", null);
          if (to != null && !to.equals(node)) continue;
          if (!pkg.equals(f.optString("package", pkg))) continue;
          String from = f.optString("from");
          Log.i(T, "<- " + f);
          switch (f.optString("type")) {
            case "hello":
              peers.put(from, f.optString("name", from));
              if (!f.optBoolean("reply")) send(hello(from, true));
              break;
            case "message":
              byte[] data = f.has("data") ? Base64.decode(f.getString("data"), Base64.DEFAULT) : new byte[0];
              Event e = new Event(from, f.getString("path"), data, f.optInt("requestId", 0));
              main.post(() -> { for (MessageClient.OnMessageReceivedListener l : listeners) l.onMessageReceived(e); });
              break;
            case "bye":
              peers.remove(from);
              break;
            default:
          }
        }
      } catch (Throwable e) {
        Log.e(T, "hub connection ended: " + e);
      }
    }

    JSONObject hello(String to, boolean reply) throws Exception {
      JSONObject h = new JSONObject().put("type", "hello").put("from", node).put("name", name)
          .put("package", pkg).put("capabilities", new org.json.JSONArray()).put("reply", reply)
          .put("internet", true).put("bluetooth", true);
      if (to != null) h.put("to", to);
      return h;
    }

    synchronized void send(JSONObject f) throws Exception {
      byte[] b = f.toString().getBytes(StandardCharsets.UTF_8);
      out.writeInt(b.length);
      out.write(b);
      out.flush();
      Log.i(T, "-> " + f);
    }
  }

  static final class Event implements MessageEvent {
    final String source, path; final byte[] data; final int id;
    Event(String s, String p, byte[] d, int i) { source = s; path = p; data = d; id = i; }
    @Override public byte[] getData() { return data; }
    @Override public String getPath() { return path; }
    @Override public int getRequestId() { return id; }
    @Override public String getSourceNodeId() { return source; }
  }

  static final class SimNode implements Node {
    final String id, name;
    SimNode(String i, String n) { id = i; name = n; }
    @Override public String getDisplayName() { return name; }
    @Override public String getId() { return id; }
    @Override public boolean isNearby() { return true; }
  }

  static final class Messages extends MessageClient {
    final Bus bus;
    Messages(Context c, Bus b) { super(c, GoogleApi.Settings.DEFAULT_SETTINGS); bus = b; }
    @Override public Task<Void> addListener(OnMessageReceivedListener l) { bus.listeners.add(l); return Tasks.forResult(null); }
    @Override public Task<Void> addListener(OnMessageReceivedListener l, Uri u, int f) { return addListener(l); }
    @Override public Task<Boolean> removeListener(OnMessageReceivedListener l) { return Tasks.forResult(bus.listeners.remove(l)); }
    @Override public Task<Void> addRpcService(RpcService s, String p) { return Tasks.forException(new UnsupportedOperationException("spike")); }
    @Override public Task<Void> addRpcService(RpcService s, String p, String a) { return addRpcService(s, p); }
    @Override public Task<Boolean> removeRpcService(RpcService s) { return Tasks.forResult(false); }
    @Override public Task<byte[]> sendRequest(String n, String p, byte[] d) { return Tasks.forException(new UnsupportedOperationException("spike")); }
    @Override public Task<Integer> sendMessage(String nodeId, String path, byte[] data) {
      int id = bus.ids.getAndIncrement();
      try {
        bus.send(new JSONObject().put("type", "message").put("from", bus.node).put("to", nodeId)
            .put("package", bus.pkg).put("path", path).put("data", Base64.encodeToString(data, Base64.NO_WRAP)));
        return Tasks.forResult(id);
      } catch (Exception e) {
        return Tasks.forException(e);
      }
    }
  }

  static final class Nodes extends NodeClient {
    final Bus bus;
    Nodes(Context c, Bus b) { super(c, GoogleApi.Settings.DEFAULT_SETTINGS); bus = b; }
    @Override public Task<List<Node>> getConnectedNodes() {
      List<Node> l = new ArrayList<>();
      for (Map.Entry<String, String> e : bus.peers.entrySet()) l.add(new SimNode(e.getKey(), e.getValue()));
      return Tasks.forResult(l);
    }
    @Override public Task<Node> getLocalNode() { return Tasks.forResult(new SimNode(bus.node, bus.name)); }
    @Override public Task<String> getCompanionPackageForNode(String n) { return Tasks.forResult(bus.pkg); }
    @Override public Task<String> getNodeId(String n) { return Tasks.forResult(n); }
  }
}
