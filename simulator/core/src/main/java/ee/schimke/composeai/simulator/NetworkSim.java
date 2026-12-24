package ee.schimke.composeai.simulator;

import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.NetworkSpecifier;
import android.os.Build;
import android.provider.Settings;
import android.telephony.ServiceState;
import android.telephony.TelephonyManager;
import ee.schimke.composeai.simulator.NetworkModel.Mode;
import ee.schimke.composeai.simulator.NetworkModel.Transport;
import ee.schimke.composeai.simulator.net.NetworkGate;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowNetworkInfo;
import org.robolectric.shadows.ShadowTelephonyManager;

/**
 * The simulated device's networks, as {@code ConnectivityManager} reports them and its callbacks
 * hear them, and as the app's real traffic meets them ({@link NetworkGate}).
 *
 * <p>Robolectric keeps one {@code NetworkInfo} per type, gives networks no capabilities, and never
 * calls a {@code NetworkCallback}. Here {@link SimulatorShadowConnectivityManager} answers every
 * query from this class's networks, and records each callback with its request, so that a change —
 * a mode, a radio, airplane mode, metering — reaches each callback the way a device delivers it:
 * {@code onAvailable} then {@code onCapabilitiesChanged} and {@code onLinkPropertiesChanged} for a
 * network that now matches its request, {@code onCapabilitiesChanged} for one that changed, {@code
 * onLost} for one gone. A default-network callback follows the default network; a {@code
 * registerNetworkCallback} sees every network its request matches (WorkManager's {@code UNMETERED}
 * constraint asks for {@code NOT_METERED}); a {@code requestNetwork} gets the best match. A newly
 * registered callback hears the current state on the next simulator cycle.
 *
 * <p>{@code NetworkInfo}, {@code isActiveNetworkMetered}, the {@code TelephonyManager} network type
 * and service state, the {@code airplane_mode_on} / {@code wifi_on} / {@code mobile_data} settings
 * and {@code CONNECTIVITY_ACTION} are kept consistent with the same state.
 *
 * <p>One instance, created before the application's {@code onCreate()}. Runs on the main thread.
 */
public final class NetworkSim {

  private static NetworkSim instance;

  /** A network the device has: its {@link Network} handle stays the same while it stays up. */
  public static final class SimNetwork {
    final Transport transport;
    final String key;
    public final Network network;
    final int netId;
    public NetworkCapabilities caps;
    public LinkProperties link;
    public NetworkInfo info;

    /** Bumped whenever the capabilities change, so callbacks hear {@code onCapabilitiesChanged}. */
    int generation;

    SimNetwork(Transport transport, String key, int netId) {
      this.transport = transport;
      this.key = key;
      this.netId = netId;
      this.network = ShadowNetwork.newInstance(netId);
    }
  }

  public enum Kind {
    DEFAULT,
    LISTEN,
    REQUEST
  }

  /** A registered callback, its request, and what it has heard so far. */
  static final class Registration {
    final ConnectivityManager.NetworkCallback callback;
    final NetworkRequest request;
    final Kind kind;

    /** netId → the generation it last heard. */
    final Map<Integer, Integer> heard = new LinkedHashMap<>();

    /** A local-only Wi-Fi network granted to this request ({@link WifiSim}). */
    SimNetwork peer;

    Registration(ConnectivityManager.NetworkCallback callback, NetworkRequest request, Kind kind) {
      this.callback = callback;
      this.request = request;
      this.kind = kind;
    }
  }

  private final Application app;
  public final NetworkModel model = new NetworkModel();

  /** {@code lte}, {@code 5g}, {@code 3g} or {@code 2g}. */
  private String cellular = "lte";

  private int downKbps;
  private int upKbps;
  private long latencyMs;
  private long kbps;
  private List<String> blocked = Collections.emptyList();

  /** The home network's own names: a name or {@code *.suffix} to its address, or null. */
  private Map<String, String> lanHosts = new LinkedHashMap<>();
  private boolean dataSaver;
  private boolean dozeRestricted;

  private List<SimNetwork> networks = new ArrayList<>();
  private int nextNetId = 100;
  private final Map<ConnectivityManager.NetworkCallback, Registration> registrations =
      new IdentityHashMap<>();

  /** In registration order, as callbacks are delivered. */
  private final List<Registration> order = new ArrayList<>();

  private Navigator navigator;
  private final WifiSim wifi;
  private BluetoothSim bluetooth;

  private NetworkSim(Application app) {
    this.app = app;
    this.wifi = new WifiSim(app, this);
  }

  /**
   * Creates the networks before the application's {@code onCreate()}, from {@code launch --network}
   * ({@code composeai.simulator.network}): a mode, {@code airplane}, or both ({@code
   * cellular,airplane}). Wi-Fi by default. For a watch on {@code wear}, {@code lte} gives it a
   * cellular radio and {@code no-wifi} puts it out of reach of any Wi-Fi network.
   */
  static void connect(Application app) {
    instance = new NetworkSim(app);
    String launch = System.getProperty("composeai.simulator.network", "wifi");
    boolean noWifi = false;
    for (String part : launch.split(",")) {
      String p = part.trim();
      if (p.isEmpty()) continue;
      if (p.equalsIgnoreCase("airplane")) instance.model.airplane(true);
      else if (p.equalsIgnoreCase("lte")) instance.model.mobile = NetworkModel.Mobile.AUTO;
      else if (p.equalsIgnoreCase("no-wifi")) noWifi = true;
      else instance.model.mode(Mode.of(p));
    }
    if (noWifi) instance.model.wifiConnected = false;
    instance.writeSettings();
    instance.apply(false);
    for (JSONObject entry : LaunchState.take("network")) {
      try {
        instance.command(entry);
      } catch (JSONException e) {
        throw new IllegalStateException("invalid launch state 'network': " + e.getMessage(), e);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The phone a watch's Bluetooth goes through

  /** Each connected Data Layer peer's own network: whether it reaches the internet. */
  private static final Map<String, Boolean> peerInternet = new LinkedHashMap<>();

  private static final List<Runnable> listeners =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * Runs [listener] after each change of this device's networks (on the main thread), so the Data
   * Layer can tell a watch its phone went offline.
   */
  public static void addListener(Runnable listener) {
    listeners.add(listener);
  }

  public static void removeListener(Runnable listener) {
    listeners.remove(listener);
  }

  /** Whether this device's default network reaches the internet, as its peers hear it. */
  public static boolean sharesInternet() {
    NetworkSim sim = instance;
    // A watch on Bluetooth borrows its phone's link; it has none of its own to share.
    return sim == null
        || (sim.model.internet() && sim.model.defaultTransport() != Transport.BLUETOOTH);
  }

  /**
   * A Data Layer peer [node] connected, or its network changed: [internet] is whether its own
   * network reaches the internet; null when it left. A watch's {@code bluetooth} network is up while
   * a peer is connected, and reaches the internet while one of them does; on {@code wear} the watch
   * chooses again. Call on the main thread.
   */
  public static void peerNetwork(String node, Boolean internet) {
    synchronized (peerInternet) {
      if (internet == null) peerInternet.remove(node);
      else peerInternet.put(node, internet);
    }
    NetworkSim sim = instance;
    if (sim == null) return;
    boolean connectedBefore = sim.model.phoneConnected;
    boolean internetBefore = sim.model.phoneInternet;
    sim.readPeers();
    if (!sim.followsPhone()) return;
    if (connectedBefore != sim.model.phoneConnected || internetBefore != sim.model.phoneInternet) {
      sim.apply(true);
    }
  }

  /** Whether this device's networks depend on its phone and the Bluetooth link to it. */
  private boolean followsPhone() {
    return model.mode == Mode.BLUETOOTH || model.mode == Mode.WEAR;
  }

  private static void runListeners() {
    for (Runnable listener : listeners) {
      try {
        listener.run();
      } catch (RuntimeException e) {
        System.err.println("network: a listener failed: " + e);
      }
    }
  }

  /**
   * The Bluetooth radio went [on] or off: a watch's {@code bluetooth} network goes with it, and a
   * phone's peers hear that their Bluetooth link to it did.
   */
  void bluetoothRadioChanged(boolean on) {
    if (!followsPhone()) {
      runListeners();
      return;
    }
    if (model.bluetoothRadio != on) apply(true);
  }

  /** Whether this device's Bluetooth radio is on, as its peers hear it: their link to it. */
  public static boolean sharesBluetooth() {
    NetworkSim sim = instance;
    return sim == null || sim.bluetooth == null || sim.bluetooth.isOn();
  }

  /**
   * A peer's {@code hello} or {@code network} [frame]: its {@code internet}, and whether its
   * Bluetooth radio is on ({@code bluetooth}), without which no watch reaches it over Bluetooth.
   * Call on the main thread.
   */
  public static void peerFrame(String node, JSONObject frame) {
    boolean internet = frame.optBoolean("internet", true);
    peerNetwork(node, frame.optBoolean("bluetooth", true) ? internet : null);
  }

  /** The hub went away: no peer is connected any more. Call on the main thread. */
  static void forgetPeers() {
    List<String> nodes;
    synchronized (peerInternet) {
      nodes = new java.util.ArrayList<>(peerInternet.keySet());
    }
    for (String node : nodes) peerNetwork(node, null);
  }

  private void readPeers() {
    synchronized (peerInternet) {
      model.phoneConnected = !peerInternet.isEmpty();
      model.phoneInternet = peerInternet.containsValue(Boolean.TRUE);
    }
  }

  /** The instance; created on first use if {@link #connect} has not run (a test, say). */
  public static NetworkSim get() {
    if (instance == null) connect(org.robolectric.RuntimeEnvironment.getApplication());
    return instance;
  }

  static NetworkSim peek() {
    return instance;
  }

  void attach(Navigator navigator, BluetoothSim bluetooth) {
    this.navigator = navigator;
    this.bluetooth = bluetooth;
    if (launchBluetooth != null && bluetooth != null) {
      bluetooth.setEnabled(launchBluetooth);
      launchBluetooth = null;
    }
  }

  /** The Bluetooth switch a launch's {@code network} state asked for, before the radio exists. */
  private Boolean launchBluetooth;

  public WifiSim wifi() {
    return wifi;
  }

  Navigator navigator() {
    return navigator;
  }

  // ---------------------------------------------------------------------------------------------
  // The `network` command

  /**
   * {@code mode}, {@code wifi} / {@code data} / {@code airplane} (radios), {@code metered} (true,
   * false, or null for the transport's own), {@code cellular} (generation), {@code downKbps} /
   * {@code upKbps} (the capabilities' estimates), {@code latencyMs} / {@code kbps} (the real
   * traffic), {@code block} (hosts), {@code dataSaver}; for a watch on {@code wear}, {@code
   * bluetooth} (that radio), {@code mobile} (none, off, auto or on: its LTE) and {@code
   * wifiWhenCharging}; plus {@code routes} / {@code addRoute} /
   * {@code clearRoutes} / {@code replay} / {@code replayMiss} / {@code ignoreQueryParams} / {@code
   * matchBody}. Each optional; returns the state.
   */
  JSONObject command(JSONObject c) throws JSONException {
    boolean airplaneBefore = model.airplane;
    if (c.has("mode")) model.mode(Mode.of(c.getString("mode")));
    if (c.has("airplane")) setAirplane(c.getBoolean("airplane"));
    if (c.has("wifi")) model.wifiRadio = c.getBoolean("wifi");
    if (c.has("data")) model.data = c.getBoolean("data");
    if (c.has("mobile")) model.mobile = NetworkModel.Mobile.of(c.getString("mobile"));
    if (c.has("wifiWhenCharging")) model.wifiWhenCharging = c.getBoolean("wifiWhenCharging");
    if (c.has("bluetooth")) {
      if (bluetooth == null) launchBluetooth = c.getBoolean("bluetooth");
      else bluetooth.setEnabled(c.getBoolean("bluetooth"));
    }
    if (c.has("metered")) model.metered = c.isNull("metered") ? null : c.getBoolean("metered");
    if (c.has("cellular")) cellular = generation(c.getString("cellular"));
    if (c.has("downKbps")) downKbps = c.getInt("downKbps");
    if (c.has("upKbps")) upKbps = c.getInt("upKbps");
    if (c.has("latencyMs")) latencyMs = c.getLong("latencyMs");
    if (c.has("kbps")) kbps = c.getLong("kbps");
    if (c.has("block")) {
      JSONArray hosts = c.getJSONArray("block");
      List<String> list = new ArrayList<>();
      for (int i = 0; i < hosts.length(); i++) list.add(hosts.getString(i));
      blocked = list;
    }
    if (c.has("dataSaver")) setDataSaver(c.getBoolean("dataSaver"));
    if (c.has("lanHosts")) {
      Map<String, String> hosts = new LinkedHashMap<>();
      if (!c.isNull("lanHosts")) {
        JSONObject names = c.getJSONObject("lanHosts");
        java.util.Iterator<String> keys = names.keys();
        while (keys.hasNext()) {
          String name = keys.next();
          hosts.put(name, names.isNull(name) ? null : names.getString(name));
        }
      }
      lanHosts = hosts;
    }
    try {
      ee.schimke.composeai.simulator.inspect.HttpReplay.applyCommand(c);
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
    writeSettings();
    apply(true);
    if (model.airplane != airplaneBefore) airplaneBroadcast();
    return state();
  }

  /**
   * The device's networks as its world keeps them ({@code sim-sysui/1}'s {@code network} part):
   * the radios and the networks in range, their conditions and the home network's names; not this
   * app's own traffic tools (replay, routes). Another app's {@link #follow} makes its networks
   * these.
   */
  JSONObject devicePart() {
    JSONObject names = new JSONObject();
    try {
      for (Map.Entry<String, String> e : lanHosts.entrySet()) {
        names.put(e.getKey(), e.getValue() == null ? JSONObject.NULL : e.getValue());
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return new Protocol.Json()
        .put("mode", model.mode.id())
        .put("airplane", model.airplane)
        .put("wifi", model.wifiRadio)
        .put("wifiBeforeAirplane", model.wifiBeforeAirplane)
        .put("associated", model.wifiConnected)
        .put("data", model.data)
        .put("mobile", model.mobile.id())
        .put("wifiWhenCharging", model.wifiWhenCharging)
        .put("metered", model.metered)
        .put("cellular", cellular)
        .put("downKbps", downKbps)
        .put("upKbps", upKbps)
        .put("latencyMs", latencyMs)
        .put("kbps", kbps)
        .put("block", new JSONArray(blocked))
        .put("lanHosts", names)
        .put("dataSaver", dataSaver)
        .object();
  }

  /**
   * Makes this app's networks the device's [part] ({@link #devicePart}), telling the app's
   * callbacks and receivers what changed as the {@code network} command does.
   */
  void follow(JSONObject part) {
    try {
      boolean airplaneBefore = model.airplane;
      Mode mode = Mode.of(part.getString("mode"));
      if (mode != model.mode) model.mode(mode);
      if (part.getBoolean("airplane") != model.airplane) setAirplane(part.getBoolean("airplane"));
      // The radios last: airplane mode and a mode switch move them, the part says where they are.
      model.wifiRadio = part.getBoolean("wifi");
      // What airplane mode off restores: the device's, not what this app's radio was as it went on.
      model.wifiBeforeAirplane = part.getBoolean("wifiBeforeAirplane");
      model.wifiConnected = part.getBoolean("associated");
      model.data = part.getBoolean("data");
      model.mobile = NetworkModel.Mobile.of(part.optString("mobile", model.mobile.id()));
      model.wifiWhenCharging = part.optBoolean("wifiWhenCharging", model.wifiWhenCharging);
      model.metered = part.isNull("metered") ? null : part.getBoolean("metered");
      cellular = generation(part.getString("cellular"));
      downKbps = part.getInt("downKbps");
      upKbps = part.getInt("upKbps");
      latencyMs = part.getLong("latencyMs");
      kbps = part.getLong("kbps");
      JSONArray hosts = part.getJSONArray("block");
      List<String> list = new ArrayList<>();
      for (int i = 0; i < hosts.length(); i++) list.add(hosts.getString(i));
      blocked = list;
      Map<String, String> names = new LinkedHashMap<>();
      JSONObject lan = part.getJSONObject("lanHosts");
      java.util.Iterator<String> keys = lan.keys();
      while (keys.hasNext()) {
        String name = keys.next();
        names.put(name, lan.isNull(name) ? null : lan.getString(name));
      }
      lanHosts = names;
      setDataSaver(part.getBoolean("dataSaver"));
      writeSettings();
      apply(true);
      if (model.airplane != airplaneBefore) airplaneBroadcast();
    } catch (JSONException e) {
      throw new IllegalArgumentException("network part: " + e.getMessage(), e);
    }
  }

  /** What the system does when a setting it acts on is put; null when it is not one of them. */
  String setting(String key, String value) {
    boolean on = !value.equals("0");
    switch (key) {
      case Settings.Global.AIRPLANE_MODE_ON:
        if (on != model.airplane) {
          setAirplane(on);
          writeSettings();
          apply(true);
          airplaneBroadcast();
        }
        return "airplane mode " + (on ? "on" : "off") + ", AIRPLANE_MODE broadcast";
      case Settings.Global.WIFI_ON:
        model.wifiRadio = on;
        writeSettings();
        apply(true);
        return "wifi " + (on ? "on" : "off");
      case "mobile_data":
        model.data = on;
        writeSettings();
        apply(true);
        return "mobile data " + (on ? "on" : "off");
      default:
        return null;
    }
  }

  private void setAirplane(boolean on) {
    model.airplane(on);
    if (bluetooth != null) bluetooth.airplane(on);
  }

  private void airplaneBroadcast() {
    Intent intent =
        new Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED).putExtra("state", model.airplane);
    if (navigator != null) navigator.broadcast(intent);
    else app.sendBroadcast(intent);
  }

  private void setDataSaver(boolean on) {
    if (on == dataSaver) return;
    dataSaver = on;
    shadowOf(manager())
        .setRestrictBackgroundStatus(
            on
                ? ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
                : ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED);
    app.sendBroadcast(new Intent(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED));
  }

  private void writeSettings() {
    android.content.ContentResolver resolver = app.getContentResolver();
    Settings.Global.putInt(resolver, Settings.Global.AIRPLANE_MODE_ON, model.airplane ? 1 : 0);
    Settings.Global.putInt(resolver, Settings.Global.WIFI_ON, model.wifiRadio ? 1 : 0);
    Settings.Global.putInt(resolver, "mobile_data", model.data ? 1 : 0);
  }

  private static String generation(String value) {
    String g = value.toLowerCase(Locale.ROOT);
    switch (g) {
      case "5g":
      case "nr":
        return "5g";
      case "4g":
      case "lte":
        return "lte";
      case "3g":
      case "hspa":
        return "3g";
      case "2g":
      case "edge":
        return "2g";
      default:
        throw new IllegalArgumentException("cellular is 5g, lte, 3g or 2g, not " + value);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Applying a change

  /**
   * Rebuilds the networks from the model, then tells everyone who listens: the managers, the
   * traffic gate, {@code CONNECTIVITY_ACTION} if the default changed, and the callbacks (now when
   * [notify], else on the next cycle).
   */
  void apply(boolean notify) {
    readPeers();
    model.bluetoothRadio = bluetooth == null || bluetooth.isOn();
    SimNetwork oldDefault = defaultNetwork();
    List<SimNetwork> next = new ArrayList<>();
    for (Transport transport : model.networks()) {
      String key = key(transport);
      SimNetwork existing = null;
      for (SimNetwork n : networks) if (n.key.equals(key)) existing = n;
      SimNetwork network =
          existing != null ? existing : new SimNetwork(transport, key, nextNetId++);
      describe(network);
      next.add(network);
    }
    networks = next;
    SimNetwork newDefault = defaultNetwork();
    if (!model.wifiRadio) {
      // Local-only Wi-Fi networks go with the radio; their requests hear onLost.
      for (Registration r : order) r.peer = null;
    }

    NetworkGate.configure(model.internet() && !dozeRestricted, latencyMs, kbps, blocked);
    NetworkGate.configureLan(model.onLan(), lanHosts);
    telephony();
    wifi.refresh();
    if (oldDefault != newDefault) {
      Intent change = new Intent(ConnectivityManager.CONNECTIVITY_ACTION);
      NetworkInfo info = newDefault != null ? newDefault.info : oldDefault.info;
      change.putExtra(ConnectivityManager.EXTRA_NETWORK_INFO, info);
      change.putExtra(ConnectivityManager.EXTRA_NETWORK_TYPE, info.getType());
      if (newDefault == null) change.putExtra(ConnectivityManager.EXTRA_NO_CONNECTIVITY, true);
      app.sendBroadcast(change);
    }
    if (notify) sync();
    runListeners();
  }

  /** Restricts or restores app network access when Doze mode enters or leaves a maintenance window. */
  void setDozeRestricted(boolean restricted) {
    if (this.dozeRestricted == restricted) return;
    this.dozeRestricted = restricted;
    NetworkGate.configure(model.internet() && !dozeRestricted, latencyMs, kbps, blocked);
  }

  private String key(Transport transport) {
    if (transport == Transport.WIFI) return "wifi:" + wifi.ssid();
    return transport.name();
  }

  /** Sets [network]'s capabilities, link properties and info from the model. */
  private void describe(SimNetwork network) {
    Transport t = network.transport;
    boolean validated = model.internet();
    boolean metered = model.isMetered(t == Transport.VPN ? Transport.WIFI : t);
    NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
    ShadowNetworkCapabilities shadow = shadowOf(caps);
    switch (t) {
      case WIFI:
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        break;
      case CELLULAR:
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR);
        break;
      case ETHERNET:
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET);
        break;
      case BLUETOOTH:
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH);
        break;
      case VPN:
        // A VPN's capabilities carry its underlying network's transport too.
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_VPN);
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        break;
    }
    capability(shadow, NetworkCapabilities.NET_CAPABILITY_INTERNET);
    capability(shadow, NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED);
    capability(shadow, NetworkCapabilities.NET_CAPABILITY_TRUSTED);
    if (t != Transport.VPN) capability(shadow, NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    capability(shadow, NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING);
    capability(shadow, NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED);
    capability(shadow, NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED);
    capability(shadow, NetworkCapabilities.NET_CAPABILITY_FOREGROUND);
    capability(shadow, 28); // NET_CAPABILITY_NOT_VCN_MANAGED, API 31.
    capability(shadow, ShadowNetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED);
    if (!metered) capability(shadow, NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    if (validated) capability(shadow, NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    else if (model.mode == Mode.CAPTIVE) {
      capability(shadow, NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    }
    int[] bandwidth = bandwidth(t);
    shadow.setLinkDownstreamBandwidthKbps(bandwidth[0]);
    shadow.setLinkUpstreamBandwidthKbps(bandwidth[1]);
    if (t == Transport.WIFI && Build.VERSION.SDK_INT >= 29) {
      try {
        shadow.setTransportInfo(wifi.connectionInfo());
      } catch (RuntimeException e) {
        // An SDK without transport info on capabilities.
      }
    }
    if (network.caps == null || !network.caps.toString().equals(caps.toString())) {
      network.generation++;
    }
    network.caps = caps;
    network.link = link(t);
    network.info = info(legacyType(t), t == Transport.CELLULAR ? networkType() : 0, true);
  }

  /**
   * A legacy {@code NetworkInfo}, named as a device names it ({@code WIFI}, {@code MOBILE} /
   * {@code LTE}); Robolectric's leaves the names null.
   */
  static NetworkInfo info(int type, int subtype, boolean connected) {
    NetworkInfo info =
        ShadowNetworkInfo.newInstance(
            connected ? NetworkInfo.DetailedState.CONNECTED : NetworkInfo.DetailedState.DISCONNECTED,
            type,
            subtype,
            true,
            connected ? NetworkInfo.State.CONNECTED : NetworkInfo.State.DISCONNECTED);
    // Robolectric's shadow answers type and state; the names are the framework's own fields.
    for (String[] field :
        new String[][] {{"mTypeName", typeName(type)}, {"mSubtypeName", subtypeName(subtype)}}) {
      try {
        java.lang.reflect.Field f = NetworkInfo.class.getDeclaredField(field[0]);
        f.setAccessible(true);
        f.set(info, field[1]);
      } catch (ReflectiveOperationException | RuntimeException e) {
        // Left unnamed.
      }
    }
    return info;
  }

  private static String typeName(int type) {
    switch (type) {
      case ConnectivityManager.TYPE_MOBILE:
        return "MOBILE";
      case ConnectivityManager.TYPE_ETHERNET:
        return "ETHERNET";
      case ConnectivityManager.TYPE_VPN:
        return "VPN";
      case ConnectivityManager.TYPE_BLUETOOTH:
        return "BLUETOOTH";
      default:
        return "WIFI";
    }
  }

  private static String subtypeName(int subtype) {
    switch (subtype) {
      case TelephonyManager.NETWORK_TYPE_NR:
        return "NR";
      case TelephonyManager.NETWORK_TYPE_LTE:
        return "LTE";
      case TelephonyManager.NETWORK_TYPE_HSPAP:
        return "HSPA+";
      case TelephonyManager.NETWORK_TYPE_EDGE:
        return "EDGE";
      default:
        return "";
    }
  }

  /** Adds [capability] where the simulated SDK has it; a newer one is out of range and skipped. */
  private static void capability(ShadowNetworkCapabilities shadow, int capability) {
    try {
      shadow.addCapability(capability);
    } catch (RuntimeException e) {
      // Not on this SDK.
    }
  }

  /** {down, up} kbps: an override, the traffic cap, or what such a link typically estimates. */
  private int[] bandwidth(Transport t) {
    int down;
    int up;
    switch (t) {
      case CELLULAR:
        switch (cellular) {
          case "5g":
            down = 150_000;
            up = 30_000;
            break;
          case "3g":
            down = 2_000;
            up = 500;
            break;
          case "2g":
            down = 100;
            up = 50;
            break;
          default:
            down = 30_000;
            up = 12_000;
        }
        break;
      case ETHERNET:
        down = 1_000_000;
        up = 1_000_000;
        break;
      case BLUETOOTH:
        // A watch's proxy over Bluetooth LE to its phone: well under a megabit.
        down = 700;
        up = 300;
        break;
      default:
        down = 60_000;
        up = 30_000;
    }
    if (kbps > 0) {
      down = (int) Math.min(down, kbps);
      up = (int) Math.min(up, kbps);
    }
    if (downKbps > 0) down = downKbps;
    if (upKbps > 0) up = upKbps;
    return new int[] {down, up};
  }

  private static int legacyType(Transport t) {
    switch (t) {
      case CELLULAR:
        return ConnectivityManager.TYPE_MOBILE;
      case ETHERNET:
        return ConnectivityManager.TYPE_ETHERNET;
      case VPN:
        return ConnectivityManager.TYPE_VPN;
      case BLUETOOTH:
        return ConnectivityManager.TYPE_BLUETOOTH;
      default:
        return ConnectivityManager.TYPE_WIFI;
    }
  }

  private int networkType() {
    switch (cellular) {
      case "5g":
        return TelephonyManager.NETWORK_TYPE_NR;
      case "3g":
        return TelephonyManager.NETWORK_TYPE_HSPAP;
      case "2g":
        return TelephonyManager.NETWORK_TYPE_EDGE;
      default:
        return TelephonyManager.NETWORK_TYPE_LTE;
    }
  }

  private static LinkProperties link(Transport t) {
    LinkProperties link = new LinkProperties();
    String address;
    int prefix;
    switch (t) {
      case CELLULAR:
        link.setInterfaceName("rmnet_data0");
        address = "10.120.4.5";
        prefix = 32;
        break;
      case ETHERNET:
        link.setInterfaceName("eth0");
        address = "192.168.0.23";
        prefix = 24;
        break;
      case VPN:
        link.setInterfaceName("tun0");
        address = "10.8.0.2";
        prefix = 24;
        break;
      case BLUETOOTH:
        link.setInterfaceName("bt-pan");
        address = "192.168.44.2";
        prefix = 24;
        break;
      default:
        link.setInterfaceName("wlan0");
        address = "192.168.1.23";
        prefix = 24;
    }
    // The home network's router answers its DNS, its own names included; elsewhere a public one.
    String dns = t == Transport.WIFI ? "192.168.1.1" : t == Transport.ETHERNET ? "192.168.0.1" : "8.8.8.8";
    try {
      InetAddress ip = InetAddress.getByName(address);
      // LinkAddress(InetAddress, int) is hidden; the framework's own code is here.
      Object linkAddress =
          android.net.LinkAddress.class
              .getConstructor(InetAddress.class, int.class)
              .newInstance(ip, prefix);
      LinkProperties.class
          .getMethod("addLinkAddress", android.net.LinkAddress.class)
          .invoke(link, linkAddress);
      link.setDnsServers(Arrays.asList(InetAddress.getByName(dns)));
    } catch (ReflectiveOperationException | java.net.UnknownHostException | RuntimeException e) {
      // The interface name alone.
    }
    return link;
  }

  /** {@code TelephonyManager.getDataNetworkType()}: the generation while on mobile data. */
  public int dataNetworkType() {
    SimNetwork def = defaultNetwork();
    boolean onCellular = def != null && def.transport == Transport.CELLULAR;
    return onCellular ? networkType() : TelephonyManager.NETWORK_TYPE_UNKNOWN;
  }

  /** The radio's network type, data or not; unknown in airplane mode. */
  public int radioNetworkType() {
    return model.airplane ? TelephonyManager.NETWORK_TYPE_UNKNOWN : networkType();
  }

  public int dataState() {
    return dataNetworkType() != TelephonyManager.NETWORK_TYPE_UNKNOWN
        ? TelephonyManager.DATA_CONNECTED
        : TelephonyManager.DATA_DISCONNECTED;
  }

  public int serviceState() {
    return model.airplane ? ServiceState.STATE_POWER_OFF : ServiceState.STATE_IN_SERVICE;
  }

  /** Tells the application's service-state listeners when airplane mode turns the radio off. */
  private void telephony() {
    TelephonyManager manager = app.getSystemService(TelephonyManager.class);
    if (manager == null) return;
    ShadowTelephonyManager shadow = shadowOf(manager);
    if (lastServiceState != serviceState()) {
      lastServiceState = serviceState();
      ServiceState service = new ServiceState();
      service.setState(lastServiceState);
      shadow.setServiceState(service);
    }
  }

  private int lastServiceState = ServiceState.STATE_IN_SERVICE;

  // ---------------------------------------------------------------------------------------------
  // Callbacks

  public void register(ConnectivityManager.NetworkCallback callback, NetworkRequest request, Kind kind) {
    Registration registration;
    synchronized (registrations) {
      Registration existing = registrations.remove(callback);
      if (existing != null) order.remove(existing);
      registration = new Registration(callback, request, kind);
      registrations.put(callback, registration);
      order.add(registration);
    }
    if (kind == Kind.REQUEST && request != null) {
      NetworkSpecifier specifier = request.getNetworkSpecifier();
      if (specifier != null && wifi.isPeerRequest(specifier)) wifi.peerRequested(registration);
    }
  }

  public void unregister(ConnectivityManager.NetworkCallback callback) {
    Registration registration;
    synchronized (registrations) {
      registration = registrations.remove(callback);
      if (registration == null) return;
      order.remove(registration);
    }
    wifi.released(registration);
  }

  Registration registration(ConnectivityManager.NetworkCallback callback) {
    synchronized (registrations) {
      return registrations.get(callback);
    }
  }

  /** Tells each callback what changed since it last heard; newly registered ones hear it all. */
  void sync() {
    List<Registration> snapshot;
    synchronized (registrations) {
      snapshot = new ArrayList<>(order);
    }
    for (Registration r : snapshot) {
      synchronized (registrations) {
        if (!registrations.containsKey(r.callback)) continue;
      }
      List<SimNetwork> target = targets(r);
      List<Integer> ids = new ArrayList<>();
      for (SimNetwork n : target) ids.add(n.netId);
      for (Integer id : new ArrayList<>(r.heard.keySet())) {
        if (ids.contains(id)) continue;
        r.heard.remove(id);
        r.callback.onLost(ShadowNetwork.newInstance(id));
      }
      for (SimNetwork n : target) {
        Integer heard = r.heard.get(n.netId);
        if (heard == null) {
          r.heard.put(n.netId, n.generation);
          r.callback.onAvailable(n.network);
          r.callback.onCapabilitiesChanged(n.network, new NetworkCapabilities(n.caps));
          r.callback.onLinkPropertiesChanged(n.network, copy(n.link));
          if (Build.VERSION.SDK_INT >= 29) r.callback.onBlockedStatusChanged(n.network, false);
        } else if (heard != n.generation) {
          r.heard.put(n.netId, n.generation);
          r.callback.onCapabilitiesChanged(n.network, new NetworkCapabilities(n.caps));
        }
      }
    }
  }

  /** Delivers to one registration now: a peer network granted, or {@code onUnavailable}. */
  void unavailable(Registration r) {
    unregister(r.callback);
    r.callback.onUnavailable();
  }

  private List<SimNetwork> targets(Registration r) {
    if (r.peer != null) return Collections.singletonList(r.peer);
    SimNetwork def = defaultNetwork();
    switch (r.kind) {
      case DEFAULT:
        return def == null ? Collections.emptyList() : Collections.singletonList(def);
      case REQUEST:
        {
          if (wifi.isPending(r)) return Collections.emptyList();
          if (def != null && matches(r.request, def)) return Collections.singletonList(def);
          for (SimNetwork n : networks) {
            if (matches(r.request, n)) return Collections.singletonList(n);
          }
          return Collections.emptyList();
        }
      default:
        {
          List<SimNetwork> all = new ArrayList<>();
          for (SimNetwork n : networks) if (matches(r.request, n)) all.add(n);
          return all;
        }
    }
  }

  /** A copy, as each callback gets its own; the copy constructor is hidden. */
  public static LinkProperties copy(LinkProperties link) {
    try {
      return LinkProperties.class.getConstructor(LinkProperties.class).newInstance(link);
    } catch (ReflectiveOperationException e) {
      return link;
    }
  }

  private static boolean matches(NetworkRequest request, SimNetwork network) {
    if (request == null) return true;
    if (Build.VERSION.SDK_INT >= 30) return request.canBeSatisfiedBy(network.caps);
    for (int transport = 0; transport <= 8; transport++) {
      if (request.hasTransport(transport) && !network.caps.hasTransport(transport)) {
        // Any one of the requested transports will do.
        boolean any = false;
        for (int other = 0; other <= 8; other++) {
          if (request.hasTransport(other) && network.caps.hasTransport(other)) any = true;
        }
        if (!any) return false;
      }
    }
    for (int capability = 0; capability < 40; capability++) {
      if (request.hasCapability(capability) && !network.caps.hasCapability(capability)) {
        return false;
      }
    }
    return true;
  }

  // ---------------------------------------------------------------------------------------------
  // Queries, for SimulatorShadowConnectivityManager

  public SimNetwork defaultNetwork() {
    return networks.isEmpty() ? null : networks.get(networks.size() - 1);
  }

  /** The device's networks, and the local-only ones granted to Wi-Fi requests. */
  public List<SimNetwork> all() {
    List<SimNetwork> all = new ArrayList<>(networks);
    for (Registration r : order) if (r.peer != null) all.add(r.peer);
    return all;
  }

  public SimNetwork find(Network network) {
    if (network == null) return null;
    for (SimNetwork n : all()) if (n.network.equals(network)) return n;
    return null;
  }

  public SimNetwork byLegacyType(int type) {
    for (SimNetwork n : networks) if (n.info.getType() == type) return n;
    return null;
  }

  public boolean isActiveNetworkMetered() {
    SimNetwork def = defaultNetwork();
    return def != null && !def.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
  }

  /** A fresh network id, for a local-only network. */
  SimNetwork newPeer(String key) {
    return new SimNetwork(Transport.WIFI, key, nextNetId++);
  }

  private ConnectivityManager manager() {
    return app.getSystemService(ConnectivityManager.class);
  }

  /** Called on each simulator cycle: callbacks registered since the last one hear the state. */
  void cycle() {
    if (model.mode == Mode.WEAR && readDemand()) apply(true);
    else sync();
  }

  /**
   * What makes a watch turn a radio on besides losing its phone: apps' outstanding requests, and
   * the charger. Whether any of it changed.
   */
  private boolean readDemand() {
    boolean wifiWanted = false;
    boolean cellularWanted = false;
    synchronized (registrations) {
      for (Registration r : order) {
        if (r.kind != Kind.REQUEST || r.request == null) continue;
        // A named Wi-Fi network is WifiSim's to grant.
        if (r.request.getNetworkSpecifier() != null) continue;
        wifiWanted |= r.request.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        cellularWanted |= r.request.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
      }
    }
    boolean charging =
        model.wifiWhenCharging
            && app.getSystemService(android.os.BatteryManager.class).isCharging();
    boolean changed =
        wifiWanted != model.wifiRequested
            || cellularWanted != model.cellularRequested
            || charging != model.charging;
    model.wifiRequested = wifiWanted;
    model.cellularRequested = cellularWanted;
    model.charging = charging;
    return changed;
  }

  // ---------------------------------------------------------------------------------------------

  JSONObject state() {
    SimNetwork def = defaultNetwork();
    JSONArray list = new JSONArray();
    for (SimNetwork n : all()) list.put(describe(n, n == def));
    Map<String, Object> gate = NetworkGate.state();
    Protocol.Json traffic = new Protocol.Json();
    for (Map.Entry<String, Object> e : gate.entrySet()) {
      Object v = e.getValue();
      traffic.put(e.getKey(), v instanceof List ? new JSONArray((List<?>) v) : v);
    }
    return new Protocol.Json()
        .put("mode", model.mode.id())
        .put("airplane", model.airplane)
        .put("wifi", model.wifiRadio)
        .put("data", model.data)
        .put("bluetooth", bluetooth == null ? null : bluetooth.isOn())
        .put("mobile", model.mobile.id())
        .put("wifiWhenCharging", model.wifiWhenCharging)
        .put("connected", def != null)
        .put("internet", model.internet())
        .put("lan", model.onLan())
        .put("default", def == null ? null : def.transport.name().toLowerCase(Locale.ROOT))
        .put("metered", isActiveNetworkMetered())
        .put("cellular", cellular)
        .put("dataSaver", dataSaver)
        .put("networks", list)
        .put("callbacks", order.size())
        .put("traffic", traffic.object())
        .put("routes", ee.schimke.composeai.simulator.inspect.HttpReplay.routeCount())
        .put("replay", ee.schimke.composeai.simulator.inspect.HttpReplay.replayStatus())
        .object();
  }

  private static JSONObject describe(SimNetwork n, boolean isDefault) {
    JSONArray caps = new JSONArray();
    for (Map.Entry<String, Integer> e : CAPABILITY_NAMES.entrySet()) {
      if (n.caps.hasCapability(e.getValue())) caps.put(e.getKey());
    }
    return new Protocol.Json()
        .put("netId", n.netId)
        .put("transport", n.transport.name().toLowerCase(Locale.ROOT))
        .put("default", isDefault)
        .put("capabilities", caps)
        .put("downKbps", n.caps.getLinkDownstreamBandwidthKbps())
        .put("upKbps", n.caps.getLinkUpstreamBandwidthKbps())
        .put("interface", n.link == null ? null : n.link.getInterfaceName())
        .object();
  }

  private static final Map<String, Integer> CAPABILITY_NAMES = new LinkedHashMap<>();

  static {
    CAPABILITY_NAMES.put("INTERNET", NetworkCapabilities.NET_CAPABILITY_INTERNET);
    CAPABILITY_NAMES.put("VALIDATED", NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    CAPABILITY_NAMES.put("CAPTIVE_PORTAL", NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    CAPABILITY_NAMES.put("NOT_METERED", NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    CAPABILITY_NAMES.put("NOT_VPN", NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    CAPABILITY_NAMES.put("NOT_ROAMING", NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING);
    CAPABILITY_NAMES.put("NOT_RESTRICTED", NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED);
  }
}
