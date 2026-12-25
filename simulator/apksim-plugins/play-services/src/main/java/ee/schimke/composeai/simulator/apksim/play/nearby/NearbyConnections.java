package ee.schimke.composeai.simulator.apksim.play.nearby;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeByteArrayField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Application;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * INearbyConnectionService, which the client of {@code Nearby.getConnectionsClient} calls: advertising, discovery, the
 * connections and what goes over them. One for the app: its client is one too. Each method is one of the service's
 * calls or something that a phone near this one does, and holds {@link Nearby}'s lock.
 */
final class NearbyConnections extends GmsBinder {
  private static final String RESULT = "com.google.android.gms.nearby.internal.connection.IResultListener";
  private static final String ADVERTISING_RESULT = "com.google.android.gms.nearby.internal.connection.IStartAdvertisingResultListener";
  private static final String DISCOVERY = "com.google.android.gms.nearby.internal.connection.IDiscoveryListener";
  private static final String LIFECYCLE = "com.google.android.gms.nearby.internal.connection.IConnectionLifecycleListener";

  // ConnectionsStatusCodes
  private static final int OK = 0;
  private static final int ALREADY_ADVERTISING = 8001;
  private static final int ALREADY_DISCOVERING = 8002;
  private static final int ALREADY_CONNECTED = 8003;
  private static final int REJECTED = 8004;
  private static final int OTHER_STRATEGY = 8008;
  private static final int OUT_OF_ORDER = 8009;
  private static final int UNKNOWN = 8011;

  /** What each needs, in the order in which an Android 17 emulator asks for it, and the code without. */
  private static final Map<String, Integer> TO_ADVERTISE = new LinkedHashMap<>();
  private static final Map<String, Integer> TO_DISCOVER = new LinkedHashMap<>();

  static {
    for (Map<String, Integer> both : List.of(TO_ADVERTISE, TO_DISCOVER)) {
      both.put("ACCESS_WIFI_STATE", 8032);
      both.put("CHANGE_WIFI_STATE", 8033);
    }
    if (Build.VERSION.SDK_INT >= 31) TO_ADVERTISE.put("BLUETOOTH_ADVERTISE", 8038);
    if (Build.VERSION.SDK_INT >= 33) TO_DISCOVER.put("NEARBY_WIFI_DEVICES", 8029);
    if (Build.VERSION.SDK_INT >= 31) TO_DISCOVER.put("BLUETOOTH_SCAN", 8037);
    TO_DISCOVER.put("ACCESS_COARSE_LOCATION", 8034);
    TO_DISCOVER.put("ACCESS_FINE_LOCATION", 8036);
  }

  private final Application app;

  NearbyConnections(Application app) {
    super("com.google.android.gms.nearby.internal.connection.INearbyConnectionService", List.of("nearby_connections 3"));
    this.app = app;
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    SafeParcels.Fields f = readArgument(data);
    if (f == null) return false;
    synchronized (Nearby.class) {
      switch (code) {
        case 2001 -> advertise(f);
        case 2002 -> {
          Nearby.advertised = null;
          Nearby.incoming = null;
          result(f, OK);
        }
        case 2003 -> discover(f);
        case 2004 -> {
          Nearby.discovered = null;
          Nearby.discovery = null;
          for (NearbyPhone p : Nearby.phones) p.found = false;
          result(f, OK);
        }
        case 2005 -> request(f);
        case 2006 -> {
          NearbyPhone p = asked(f, 3);
          if (p == null) return true;
          p.payloads = f.binder(5);
          result(f, OK);
          settle(p);
        }
        case 2007 -> {
          NearbyPhone p = asked(f, 2);
          if (p == null) return true;
          result(f, OK);
          refuse(p);
        }
        case 2008 -> send(f);
        case 2009 -> {
          NearbyPhone p = Nearby.phone(f.string(1));
          if (p == null) return true;
          Nearby.PAYLOADS.left(p);
          p.apart();  // the app does not hear that it is disconnected, which it does itself
        }
        case 2010 -> {
          for (NearbyPhone p : Nearby.phones) Nearby.PAYLOADS.left(p);
          Nearby.stopAll();
        }
        case 2011 -> {  // the client goes, and tells the app itself
          Nearby.PAYLOADS.forget();
          Nearby.stopAll();
        }
        case 2012 -> {
          Nearby.PAYLOADS.cancel(f.longer(2, 0));
          result(f, OK);
        }
        default -> {
          return false;
        }
      }
    }
    return true;
  }

  // What the app asks for.

  private void advertise(SafeParcels.Fields f) {
    int no = refusal(TO_ADVERTISE, Nearby.advertised != null ? ALREADY_ADVERTISING : 0, f.object(6));
    String name = f.string(3) != null ? f.string(3) : f.bytes(8) == null ? "" : new String(f.bytes(8), StandardCharsets.UTF_8);
    if (no == 0) {
      Nearby.advertised = f.string(4);
      Nearby.advertisedAs = name;
      Nearby.incoming = f.binder(7);
    }
    IBinder listener = f.binder(1);
    if (listener == null) return;
    send(listener, ADVERTISING_RESULT, 2, p -> {
      p.writeInt(1);
      int params = beginSafeParcel(p);  // OnStartAdvertisingResultParams
      writeIntField(p, 1, no);
      writeStringField(p, 2, name);
      finishSafeParcel(p, params);
    });
  }

  private void discover(SafeParcels.Fields f) {
    int no = refusal(TO_DISCOVER, Nearby.discovered != null ? ALREADY_DISCOVERING : 0, f.object(5));
    result(f, no);
    if (no != 0) return;
    Nearby.discovered = f.string(3);
    Nearby.discovery = f.binder(6);
    for (NearbyPhone p : List.copyOf(Nearby.phones)) find(p);
  }

  /** The code with which advertising or discovery does not start, or 0. */
  private int refusal(Map<String, Integer> needs, int already, SafeParcels.Fields options) {
    if (Nearby.failure != 0) return Nearby.failure;
    for (Map.Entry<String, Integer> need : needs.entrySet()) {
      if (app.checkSelfPermission("android.permission." + need.getKey()) != PackageManager.PERMISSION_GRANTED) {
        System.err.println("[apksim] nearby: the app does not hold " + need.getKey());
        return need.getValue();
      }
    }
    if (already != 0) return already;
    SafeParcels.Fields s = options == null ? null : options.object(1);
    String strategy = s == null ? null : s.integer(3, 0) + "/" + s.integer(4, 0);
    boolean active = Nearby.advertised != null || Nearby.discovered != null || Nearby.phones.stream().anyMatch(p -> p.connected);
    if (active && Nearby.strategy != null && !Nearby.strategy.equals(strategy)) return OTHER_STRATEGY;
    Nearby.strategy = strategy;
    return 0;
  }

  private void request(SafeParcels.Fields f) {
    NearbyPhone p = Nearby.phone(f.string(5));
    int no = Nearby.failure != 0 ? Nearby.failure : p == null || !p.known ? UNKNOWN : p.connected ? ALREADY_CONNECTED : p.pending() ? OUT_OF_ORDER : OK;
    result(f, no);
    if (no == OK) initiate(p, f.binder(7), false);
  }

  /** The phone whose connection the app is asked about in field {@code id}; null when there is none, which it is told. */
  private NearbyPhone asked(SafeParcels.Fields f, int id) {
    NearbyPhone p = Nearby.phone(f.string(id));
    if (p != null && p.pending() && p.payloads == null) return p;
    result(f, p == null || p.lifecycle == null ? UNKNOWN : p.connected ? ALREADY_CONNECTED : OUT_OF_ORDER);
    return null;
  }

  private void send(SafeParcels.Fields f) {
    List<NearbyPhone> to = new ArrayList<>();
    String[] ids = f.stringArray(2);
    for (String id : ids == null ? new String[0] : ids) {
      NearbyPhone p = Nearby.phone(id);
      if (p != null && p.connected) to.add(p);
    }
    SafeParcels.Fields payload = f.object(3);
    result(f, to.isEmpty() || payload == null ? UNKNOWN : OK);
    if (payload != null) Nearby.PAYLOADS.send(to, payload);
  }

  private static void result(SafeParcels.Fields f, int code) {
    IBinder listener = f.binder(1);
    if (listener != null) send(listener, RESULT, 2, p -> p.writeInt(code));
  }

  // What the phones do.

  /** {@code phone} is near: found, if the app looks for what it advertises. */
  static void find(NearbyPhone phone) {
    String service = Nearby.discovered;
    if (service == null || phone.found || (phone.service != null && !phone.service.equals(service))) return;
    phone.found = true;
    phone.known = true;
    send(Nearby.discovery, DISCOVERY, 2, p -> {
      p.writeInt(1);
      int params = beginSafeParcel(p);  // OnEndpointFoundParams
      writeStringField(p, 1, phone.id);
      writeStringField(p, 2, service);
      writeStringField(p, 3, phone.name);
      writeByteArrayField(p, 5, phone.info());
      finishSafeParcel(p, params);
    });
  }

  /** {@code phone} is out of reach. */
  static void lose(NearbyPhone phone) {
    if (phone.connected) disconnect(phone);
    else if (phone.lifecycle != null) refuse(phone);
    phone.known = false;
    if (!phone.found) return;
    phone.found = false;
    send(Nearby.discovery, DISCOVERY, 3, p -> {
      p.writeInt(1);
      int params = beginSafeParcel(p);  // OnEndpointLostParams
      writeStringField(p, 1, phone.id);
      finishSafeParcel(p, params);
    });
  }

  /** A connection is asked for, by {@code phone} or the app: both hear of it, and are to accept. */
  static void initiate(NearbyPhone phone, IBinder lifecycle, boolean incoming) {
    phone.lifecycle = lifecycle;
    phone.accepted = Nearby.answer.equals("accept");
    byte[] secret = ("apksim " + phone.id).getBytes(StandardCharsets.UTF_8);
    tell(phone, 2, p -> {  // OnConnectionInitiatedParams
      writeStringField(p, 2, phone.name);
      writeStringField(p, 3, phone.id);
      writeBoolField(p, 4, incoming);
      writeByteArrayField(p, 6, secret);
      writeByteArrayField(p, 7, phone.info());
    });
    phone.refuses = Nearby.answer.equals("reject");
  }

  /** Connects once both have accepted. */
  static void settle(NearbyPhone phone) {
    if (phone.refuses) refuse(phone);
    if (!phone.accepted || phone.payloads == null) return;
    phone.connected = true;
    tell(phone, 3, p -> writeIntField(p, 2, OK));  // OnConnectionResultParams
    tell(phone, 5, p -> writeIntField(p, 2, 3));  // OnBandwidthChangedParams: high, over Wi-Fi
  }

  /** One of the two does not accept, which both hear. */
  static void refuse(NearbyPhone phone) {
    tell(phone, 3, p -> writeIntField(p, 2, REJECTED));
    phone.apart();
  }

  static void disconnect(NearbyPhone phone) {
    Nearby.PAYLOADS.left(phone);
    tell(phone, 4, p -> {});  // OnDisconnectedParams
    phone.apart();
  }

  private static void tell(NearbyPhone phone, int code, Consumer<Parcel> more) {
    send(phone.lifecycle, LIFECYCLE, code, p -> {
      p.writeInt(1);
      int params = beginSafeParcel(p);
      writeStringField(p, 1, phone.id);
      more.accept(p);
      finishSafeParcel(p, params);
    });
  }
}
