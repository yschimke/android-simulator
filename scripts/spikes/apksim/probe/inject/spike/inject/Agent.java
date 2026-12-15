package spike.inject;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.Cursor;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.IBinder;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Spike agent: code that was not in the app as built. Probes sockets to a host hub (a sim-transport
 * hello frame, int32 big-endian length + UTF-8 JSON) and cross-app calls, logging under SPIKE.
 */
public final class Agent {
  static final String T = "SPIKE";

  public static void run(Context ctx, Intent launch) {
    Log.i(T, "agent loaded by " + Agent.class.getClassLoader() + " in pid " + android.os.Process.myPid());
    String hub = prop("spike.hub", launch == null ? null : launch.getStringExtra("hub"));
    String unix = prop("spike.unix", launch == null ? null : launch.getStringExtra("unix"));
    String node = prop("spike.node", "apksim-sim");
    final Context app = ctx.getApplicationContext();
    new Thread(() -> {
      if (hub != null) tcp(hub, node, app.getPackageName());
      if (unix != null) unix(unix, node, app.getPackageName());
    }, "spike-sockets").start();
    if (prop("spike.hooks", "0").equals("1")) Hooks.install();
    crossApp(ctx);
  }

  static String prop(String key, String fallback) {
    try {
      Class<?> sp = Class.forName("android.os.SystemProperties");
      String v = (String) sp.getMethod("get", String.class).invoke(null, key);
      if (v != null && !v.isEmpty()) {
        Log.i(T, "sysprop " + key + "=" + v);
        return v;
      }
    } catch (Throwable e) {
      Log.w(T, "SystemProperties: " + e);
    }
    return fallback;
  }

  static byte[] hello(String node, String pkg) {
    String json = "{\"type\":\"hello\",\"from\":\"" + node + "\",\"name\":\"apksim\",\"package\":\""
        + pkg + "\",\"capabilities\":[\"apksim_spike\"],\"reply\":false,\"internet\":true,\"bluetooth\":true}";
    return json.getBytes(StandardCharsets.UTF_8);
  }

  static void exchange(InputStream in, OutputStream out, String node, String pkg, String how) throws Exception {
    DataOutputStream o = new DataOutputStream(out);
    byte[] h = hello(node, pkg);
    o.writeInt(h.length);
    o.write(h);
    o.flush();
    Log.i(T, how + ": sent hello (" + h.length + " bytes)");
    DataInputStream i = new DataInputStream(in);
    for (int n = 0; n < 4; n++) {
      int len = i.readInt();
      byte[] b = new byte[len];
      i.readFully(b);
      String frame = new String(b, StandardCharsets.UTF_8);
      Log.i(T, how + ": received " + frame);
      if (frame.contains("\"type\":\"message\"")) {
        String reply = "{\"type\":\"message\",\"from\":\"" + node + "\",\"package\":\"" + pkg
            + "\",\"path\":\"/spike/pong\",\"data\":\"cG9uZw==\"}";
        byte[] r = reply.getBytes(StandardCharsets.UTF_8);
        o.writeInt(r.length);
        o.write(r);
        o.flush();
        Log.i(T, how + ": sent message /spike/pong");
      }
    }
  }

  static void tcp(String hub, String node, String pkg) {
    try {
      int colon = hub.lastIndexOf(':');
      Socket s = new Socket();
      s.connect(new InetSocketAddress(hub.substring(0, colon), Integer.parseInt(hub.substring(colon + 1))), 3000);
      s.setSoTimeout(10000);
      Log.i(T, "tcp: connected to " + hub);
      exchange(s.getInputStream(), s.getOutputStream(), node, pkg, "tcp");
      s.close();
    } catch (Throwable e) {
      Log.e(T, "tcp: FAILED " + e);
      tcp4(hub, node, pkg);
    }
  }

  /** java.net.Socket is always AF_INET6 in libcore; on a host without IPv6, open AF_INET by hand. */
  static void tcp4(String hub, String node, String pkg) {
    try {
      int colon = hub.lastIndexOf(':');
      java.io.FileDescriptor fd = android.system.Os.socket(android.system.OsConstants.AF_INET,
          android.system.OsConstants.SOCK_STREAM, 0);
      android.system.Os.connect(fd, java.net.InetAddress.getByName(hub.substring(0, colon)),
          Integer.parseInt(hub.substring(colon + 1)));
      Log.i(T, "tcp4: connected to " + hub + " with Os.socket(AF_INET)");
      exchange(new java.io.FileInputStream(fd), new java.io.FileOutputStream(fd), node + "-tcp4", pkg, "tcp4");
      android.system.Os.close(fd);
    } catch (Throwable e) {
      Log.e(T, "tcp4: FAILED " + e);
    }
  }

  static void unix(String path, String node, String pkg) {
    try {
      LocalSocket s = new LocalSocket();
      s.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
      s.setSoTimeout(10000);
      Log.i(T, "unix: connected to " + path);
      exchange(s.getInputStream(), s.getOutputStream(), node + "-unix", pkg, "unix");
      s.close();
    } catch (Throwable e) {
      Log.e(T, "unix: FAILED " + e);
    }
  }

  static void crossApp(Context ctx) {
    String peer = "spike.peer";
    try {
      boolean ok = ctx.bindService(new Intent().setComponent(new ComponentName(peer, peer + ".PeerService")),
          new ServiceConnection() {
            public void onServiceConnected(ComponentName n, IBinder b) { Log.i(T, "bindService: connected " + n + " " + b); }
            public void onServiceDisconnected(ComponentName n) { Log.i(T, "bindService: disconnected " + n); }
          }, Context.BIND_AUTO_CREATE);
      Log.i(T, "bindService(foreign) returned " + ok);
    } catch (Throwable e) {
      Log.e(T, "bindService(foreign) threw " + e);
    }
    try {
      Cursor c = ctx.getContentResolver().query(Uri.parse("content://spike.peer.provider/x"), null, null, null, null);
      Log.i(T, "query(foreign authority) returned " + c + (c == null ? "" : " rows=" + c.getCount()));
    } catch (Throwable e) {
      Log.e(T, "query(foreign authority) threw " + e);
    }
    try {
      ctx.sendBroadcast(new Intent("spike.PING").setPackage(peer));
      ctx.sendBroadcast(new Intent("spike.PING"));
      Log.i(T, "sendBroadcast returned");
    } catch (Throwable e) {
      Log.e(T, "sendBroadcast threw " + e);
    }
    try {
      ctx.startActivity(new Intent().setComponent(new ComponentName(peer, peer + ".PeerActivity"))
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      Log.i(T, "startActivity(foreign) returned");
    } catch (Throwable e) {
      Log.e(T, "startActivity(foreign) threw " + e);
    }
  }
}
