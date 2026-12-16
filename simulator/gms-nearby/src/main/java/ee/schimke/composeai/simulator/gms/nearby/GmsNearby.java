package ee.schimke.composeai.simulator.gms.nearby;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.PlayServices;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Google Play services Nearby Connections ({@code
 * com.google.android.gms.nearby.Nearby} and {@code
 * com.google.android.gms.nearby.connection.ConnectionsClient}).
 *
 * <p>Controlled via the simulator {@code nearby} command to simulate peer discovery, incoming
 * connections, remote accept/reject/disconnect, and incoming payloads.
 */
public final class GmsNearby {

  public static final int PAYLOAD_TYPE_BYTES = 1;
  public static final int PAYLOAD_TYPE_FILE = 2;
  public static final int PAYLOAD_TYPE_STREAM = 3;

  public static final int TRANSFER_STATUS_SUCCESS = 1;
  public static final int TRANSFER_STATUS_FAILURE = 2;
  public static final int TRANSFER_STATUS_IN_PROGRESS = 3;
  public static final int TRANSFER_STATUS_CANCELED = 4;

  static {
    PlayServices.registerSimulatedApi(GmsNearby::isNearbyClient);
  }

  static boolean isNearbyClient(Object api) {
    if (api == null) return false;
    for (Class<?> iface : api.getClass().getInterfaces()) {
      if ("com.google.android.gms.nearby.connection.ConnectionsClient".equals(iface.getName())) {
        return true;
      }
    }
    return false;
  }

  private static volatile GmsNearby active;

  private final Application app;
  private final Executor main;
  private final Object lock = new Object();

  private boolean advertising;
  private String advertisingServiceId = "";
  private String advertisingEndpointName = "";
  private String advertisingStrategy = "";
  private Object advertisingCallback;
  private ClassLoader advertisingLoader;

  private boolean discovering;
  private String discoveryServiceId = "";
  private String discoveryStrategy = "";
  private Object discoveryCallback;
  private ClassLoader discoveryLoader;

  private final Map<String, DiscoveredEndpoint> discoveredEndpoints = new LinkedHashMap<>();
  private final Map<String, PendingConnection> pendingConnections = new LinkedHashMap<>();
  private final Map<String, ConnectedEndpoint> connectedEndpoints = new LinkedHashMap<>();
  private final List<SentPayload> sentPayloads = new ArrayList<>();

  private GmsNearby(Application app, Executor main) {
    this.app = app;
    this.main = main;
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("nearby");

  /**
   * Whether the app is using Nearby now: advertising, discovering, or with a pending or open
   * connection. Its control panel's "in use".
   */
  public boolean inUse() {
    synchronized (lock) {
      return advertising
          || discovering
          || !pendingConnections.isEmpty()
          || !connectedEndpoints.isEmpty();
    }
  }

  public static GmsNearby install(Application app) {
    GmsNearby existing = active;
    if (existing != null && existing.app == app) {
      return existing;
    }
    Handler handler = new Handler(Looper.getMainLooper());
    GmsNearby engine = new GmsNearby(app, handler::post);
    active = engine;
    return engine;
  }

  static GmsNearby installForTest(Executor main) {
    GmsNearby engine = new GmsNearby(null, main);
    active = engine;
    return engine;
  }

  public static GmsNearby current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static GmsNearby getOrCreate() {
    GmsNearby cur = active;
    if (cur != null) return cur;
    GmsNearby created = new GmsNearby(null, defaultMainExecutor());
    active = created;
    return created;
  }

  private static Executor defaultMainExecutor() {
    try {
      Looper mainLooper = Looper.getMainLooper();
      if (mainLooper != null) {
        Handler h = new Handler(mainLooper);
        return h::post;
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return Runnable::run;
  }

  /** Creates a simulated {@code ConnectionsClient} dynamic proxy against {@code loader}. */
  public Object createConnectionsClient(ClassLoader loader) {
    try {
      Class<?> iface =
          Class.forName(
              "com.google.android.gms.nearby.connection.ConnectionsClient", false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = args == null ? new Object[0] : args;
            switch (name) {
              case "toString":
                return "SimulatedConnectionsClient";
              case "hashCode":
                return System.identityHashCode(p);
              case "equals":
                return safeArgs.length == 1 && p == safeArgs[0];
              case "startAdvertising":
                return handleStartAdvertising(loader, safeArgs);
              case "stopAdvertising":
                handleStopAdvertising();
                return null;
              case "startDiscovery":
                return handleStartDiscovery(loader, safeArgs);
              case "stopDiscovery":
                handleStopDiscovery();
                return null;
              case "requestConnection":
                return handleRequestConnection(loader, safeArgs);
              case "acceptConnection":
                return handleAcceptConnection(loader, safeArgs);
              case "rejectConnection":
                return handleRejectConnection(loader, safeArgs);
              case "disconnectFromEndpoint":
                if (safeArgs.length > 0 && safeArgs[0] instanceof String) {
                  handleDisconnectFromEndpoint((String) safeArgs[0]);
                }
                return null;
              case "stopAllEndpoints":
                handleStopAllEndpoints();
                return null;
              case "sendPayload":
                return handleSendPayload(loader, safeArgs);
              case "cancelPayload":
                return handleCancelPayload(loader);
              default:
                return defaultReturn(method.getReturnType(), loader);
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** The first permission Play services finds missing on this device, or null. */
  private String missingPermission(boolean advertise) {
    if (app == null) return null;
    return missingPermission(
        advertise,
        android.os.Build.VERSION.SDK_INT,
        permission ->
            app.checkSelfPermission("android.permission." + permission)
                == android.content.pm.PackageManager.PERMISSION_GRANTED);
  }

  /**
   * The first permission Play services finds missing before advertising or discovering, in the
   * order an Android 17 emulator checks them: the Wi-Fi state permissions an app must declare, then
   * {@code BLUETOOTH_ADVERTISE} to advertise, or {@code NEARBY_WIFI_DEVICES}, {@code BLUETOOTH_SCAN}
   * and coarse then fine location to discover. Null when none is missing.
   */
  static String missingPermission(
      boolean advertise, int sdk, java.util.function.Predicate<String> granted) {
    List<String> needed = new ArrayList<>();
    needed.add("ACCESS_WIFI_STATE");
    needed.add("CHANGE_WIFI_STATE");
    if (advertise) {
      if (sdk >= 31) needed.add("BLUETOOTH_ADVERTISE");
    } else {
      if (sdk >= 33) needed.add("NEARBY_WIFI_DEVICES");
      if (sdk >= 31) needed.add("BLUETOOTH_SCAN");
      needed.add("ACCESS_COARSE_LOCATION");
      needed.add("ACCESS_FINE_LOCATION");
    }
    for (String permission : needed) {
      if (!granted.test(permission)) return permission;
    }
    return null;
  }

  /** {@code ConnectionsStatusCodes}' MISSING_PERMISSION_* code for each permission. */
  private static final Map<String, Integer> MISSING_PERMISSION_CODES =
      Map.of(
          "NEARBY_WIFI_DEVICES", 8029,
          "ACCESS_WIFI_STATE", 8032,
          "CHANGE_WIFI_STATE", 8033,
          "ACCESS_COARSE_LOCATION", 8034,
          "ACCESS_FINE_LOCATION", 8036,
          "BLUETOOTH_SCAN", 8037,
          "BLUETOOTH_ADVERTISE", 8038);

  Object missingPermissionFailure(ClassLoader loader, String permission) {
    return GmsNearbyTasks.deferredFailure(
        loader,
        main,
        GmsNearbyTasks.apiException(
            loader, MISSING_PERMISSION_CODES.get(permission), "MISSING_PERMISSION_" + permission));
  }

  private Object handleStartAdvertising(ClassLoader loader, Object[] args) {
    Exception psErr = GmsNearbyTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsNearbyTasks.deferredFailure(loader, main, psErr);
    }
    String missing = missingPermission(true);
    if (missing != null) return missingPermissionFailure(loader, missing);
    String endpointName = extractEndpointName(args.length > 0 ? args[0] : null);
    String serviceId = args.length > 1 && args[1] instanceof String ? (String) args[1] : "";
    Object callback = args.length > 2 ? args[2] : null;
    Object options = args.length > 3 ? args[3] : null;
    String strategy = extractStrategy(options);

    synchronized (lock) {
      if (advertising) {
        return GmsNearbyTasks.deferredFailure(
            loader,
            main,
            GmsNearbyTasks.apiException(
                loader, GmsNearbyTasks.STATUS_ALREADY_ADVERTISING, "Already advertising"));
      }
      advertising = true;
      advertisingEndpointName = endpointName;
      advertisingServiceId = serviceId;
      advertisingStrategy = strategy;
      advertisingCallback = callback;
      advertisingLoader = loader;
    }
    return GmsNearbyTasks.deferredResult(loader, main, null);
  }

  private void handleStopAdvertising() {
    synchronized (lock) {
      advertising = false;
      advertisingEndpointName = "";
      advertisingServiceId = "";
      advertisingStrategy = "";
      advertisingCallback = null;
      advertisingLoader = null;
    }
  }

  private Object handleStartDiscovery(ClassLoader loader, Object[] args) {
    Exception psErr = GmsNearbyTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsNearbyTasks.deferredFailure(loader, main, psErr);
    }
    String missing = missingPermission(false);
    if (missing != null) return missingPermissionFailure(loader, missing);
    String serviceId = args.length > 0 && args[0] instanceof String ? (String) args[0] : "";
    Object callback = args.length > 1 ? args[1] : null;
    Object options = args.length > 2 ? args[2] : null;
    String strategy = extractStrategy(options);

    List<DiscoveredEndpoint> alreadyDiscovered = new ArrayList<>();
    synchronized (lock) {
      if (discovering) {
        return GmsNearbyTasks.deferredFailure(
            loader,
            main,
            GmsNearbyTasks.apiException(
                loader, GmsNearbyTasks.STATUS_ALREADY_DISCOVERING, "Already discovering"));
      }
      discovering = true;
      discoveryServiceId = serviceId;
      discoveryStrategy = strategy;
      discoveryCallback = callback;
      discoveryLoader = loader;
      for (DiscoveredEndpoint ep : discoveredEndpoints.values()) {
        if (ep.serviceId.isEmpty() || serviceId.isEmpty() || ep.serviceId.equals(serviceId)) {
          alreadyDiscovered.add(ep);
        }
      }
    }
    for (DiscoveredEndpoint ep : alreadyDiscovered) {
      String effectiveServiceId = ep.serviceId.isEmpty() ? serviceId : ep.serviceId;
      dispatchEndpointFound(loader, callback, ep.endpointId, effectiveServiceId, ep.endpointName);
    }
    return GmsNearbyTasks.deferredResult(loader, main, null);
  }

  private void handleStopDiscovery() {
    synchronized (lock) {
      discovering = false;
      discoveryServiceId = "";
      discoveryStrategy = "";
      discoveryCallback = null;
      discoveryLoader = null;
    }
  }

  private Object handleRequestConnection(ClassLoader loader, Object[] args) {
    Exception psErr = GmsNearbyTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsNearbyTasks.deferredFailure(loader, main, psErr);
    }
    String endpointId = args.length > 1 && args[1] instanceof String ? (String) args[1] : "";
    Object callback = args.length > 2 ? args[2] : null;
    if (endpointId.isEmpty()) {
      return GmsNearbyTasks.deferredFailure(
          loader,
          main,
          GmsNearbyTasks.apiException(
              loader, GmsNearbyTasks.STATUS_ENDPOINT_UNKNOWN, "Endpoint ID is empty"));
    }

    String remoteName;
    String authDigits = "1234";
    PendingConnection pending;
    synchronized (lock) {
      if (connectedEndpoints.containsKey(endpointId)) {
        return GmsNearbyTasks.deferredFailure(
            loader,
            main,
            GmsNearbyTasks.apiException(
                loader,
                GmsNearbyTasks.STATUS_ALREADY_CONNECTED_TO_ENDPOINT,
                "Already connected to " + endpointId));
      }
      DiscoveredEndpoint discovered = discoveredEndpoints.get(endpointId);
      remoteName = discovered != null ? discovered.endpointName : endpointId;
      pending = new PendingConnection(endpointId, remoteName, false, authDigits, callback, loader);
      pendingConnections.put(endpointId, pending);
    }
    dispatchConnectionInitiated(loader, callback, pending);
    return GmsNearbyTasks.deferredResult(loader, main, null);
  }

  private Object handleAcceptConnection(ClassLoader loader, Object[] args) {
    Exception psErr = GmsNearbyTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsNearbyTasks.deferredFailure(loader, main, psErr);
    }
    String endpointId = args.length > 0 && args[0] instanceof String ? (String) args[0] : "";
    Object payloadCallback = args.length > 1 ? args[1] : null;

    Object lifecycleCallback = null;
    ClassLoader cbLoader = loader;
    boolean establish = false;
    synchronized (lock) {
      PendingConnection pending = pendingConnections.get(endpointId);
      if (pending == null) {
        return GmsNearbyTasks.deferredFailure(
            loader,
            main,
            GmsNearbyTasks.apiException(
                loader,
                GmsNearbyTasks.STATUS_ENDPOINT_UNKNOWN,
                "No pending connection for " + endpointId));
      }
      pending.localAccepted = true;
      pending.payloadCallback = payloadCallback;
      if (pending.remoteAccepted) {
        pendingConnections.remove(endpointId);
        connectedEndpoints.put(
            endpointId,
            new ConnectedEndpoint(
                endpointId,
                pending.endpointName,
                pending.lifecycleCallback,
                payloadCallback,
                pending.loader != null ? pending.loader : loader));
        lifecycleCallback = pending.lifecycleCallback;
        cbLoader = pending.loader != null ? pending.loader : loader;
        establish = true;
      }
    }
    if (establish) {
      dispatchConnectionResult(
          cbLoader, lifecycleCallback, endpointId, GmsNearbyTasks.STATUS_OK, "OK");
    }
    return GmsNearbyTasks.deferredResult(loader, main, null);
  }

  private Object handleRejectConnection(ClassLoader loader, Object[] args) {
    Exception psErr = GmsNearbyTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsNearbyTasks.deferredFailure(loader, main, psErr);
    }
    String endpointId = args.length > 0 && args[0] instanceof String ? (String) args[0] : "";

    PendingConnection removed;
    synchronized (lock) {
      removed = pendingConnections.remove(endpointId);
    }
    if (removed == null) {
      return GmsNearbyTasks.deferredFailure(
          loader,
          main,
          GmsNearbyTasks.apiException(
              loader,
              GmsNearbyTasks.STATUS_ENDPOINT_UNKNOWN,
              "No pending connection for " + endpointId));
    }
    dispatchConnectionResult(
        removed.loader != null ? removed.loader : loader,
        removed.lifecycleCallback,
        endpointId,
        GmsNearbyTasks.STATUS_CONNECTION_REJECTED,
        "Connection rejected");
    return GmsNearbyTasks.deferredResult(loader, main, null);
  }

  private void handleDisconnectFromEndpoint(String endpointId) {
    synchronized (lock) {
      connectedEndpoints.remove(endpointId);
      pendingConnections.remove(endpointId);
    }
  }

  private void handleStopAllEndpoints() {
    synchronized (lock) {
      connectedEndpoints.clear();
      pendingConnections.clear();
      discoveredEndpoints.clear();
    }
  }

  private Object handleSendPayload(ClassLoader loader, Object[] args) {
    Exception psErr = GmsNearbyTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsNearbyTasks.deferredFailure(loader, main, psErr);
    }
    if (args.length < 2 || args[1] == null) {
      return GmsNearbyTasks.deferredFailure(
          loader,
          main,
          GmsNearbyTasks.apiException(loader, GmsNearbyTasks.STATUS_ERROR, "Missing payload"));
    }
    List<String> targetIds = extractEndpointIds(args[0]);
    if (targetIds.isEmpty()) {
      return GmsNearbyTasks.deferredFailure(
          loader,
          main,
          GmsNearbyTasks.apiException(
              loader, GmsNearbyTasks.STATUS_ENDPOINT_UNKNOWN, "No target endpoints"));
    }

    PayloadInfo info = extractPayloadInfo(args[1]);
    List<ConnectedEndpoint> targets = new ArrayList<>();
    synchronized (lock) {
      for (String id : targetIds) {
        ConnectedEndpoint ep = connectedEndpoints.get(id);
        if (ep != null) {
          targets.add(ep);
        }
      }
      if (targets.isEmpty()) {
        return GmsNearbyTasks.deferredFailure(
            loader,
            main,
            GmsNearbyTasks.apiException(
                loader, GmsNearbyTasks.STATUS_ENDPOINT_UNKNOWN, "No connected target endpoints"));
      }
      for (ConnectedEndpoint ep : targets) {
        sentPayloads.add(
            new SentPayload(
                ep.endpointId,
                info.payloadId,
                info.type,
                info.size,
                info.base64,
                info.filePath));
      }
    }
    long totalBytes = Math.max(0L, info.size);
    for (ConnectedEndpoint ep : targets) {
      if (ep.payloadCallback != null) {
        dispatchPayloadTransferUpdate(
            ep.loader != null ? ep.loader : loader,
            ep.payloadCallback,
            ep.endpointId,
            info.payloadId,
            TRANSFER_STATUS_SUCCESS,
            totalBytes,
            totalBytes);
      }
    }
    return GmsNearbyTasks.deferredResult(loader, main, null);
  }

  private Object handleCancelPayload(ClassLoader loader) {
    Exception psErr = GmsNearbyTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsNearbyTasks.deferredFailure(loader, main, psErr);
    }
    return GmsNearbyTasks.deferredResult(loader, main, null);
  }

  private Object defaultReturn(Class<?> returnType, ClassLoader loader) {
    if ("com.google.android.gms.tasks.Task".equals(returnType.getName())) {
      Exception psErr = GmsNearbyTasks.playServicesError(loader);
      if (psErr != null) return GmsNearbyTasks.deferredFailure(loader, main, psErr);
      return GmsNearbyTasks.deferredResult(loader, main, null);
    }
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    return null;
  }

  /**
   * Handles the simulator {@code nearby} control command:
   *
   * <ul>
   *   <li>{@code action: "discoverEndpoint"} — announces a discovered endpoint ({@code endpointId},
   *       optional {@code endpointName}, {@code serviceId})
   *   <li>{@code action: "loseEndpoint"} — removes a discovered endpoint ({@code endpointId})
   *   <li>{@code action: "incomingConnection"} — initiates an incoming connection to the advertiser
   *       ({@code endpointId}, optional {@code endpointName}, {@code authToken}/{@code
   *       authenticationDigits}, {@code autoAccept})
   *   <li>{@code action: "accept"} — remote endpoint accepts a pending connection ({@code
   *       endpointId})
   *   <li>{@code action: "reject"} — remote endpoint rejects a pending connection ({@code
   *       endpointId})
   *   <li>{@code action: "disconnect"} — remote endpoint disconnects ({@code endpointId})
   *   <li>{@code action: "receivePayload"} — delivers a BYTES payload from a connected endpoint
   *       ({@code endpointId}, {@code base64} or {@code utf8}/{@code text}/{@code data})
   *   <li>{@code action: "clear"} — clears all advertising, discovery, endpoints, and sent payloads
   *   <li>{@code action: "state"} (or omitted) — returns current state snapshot
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    String action = c.optString("action", "state").trim().toLowerCase(Locale.ROOT);
    switch (action) {
      case "":
      case "state":
        return describe();
      case "clear":
        clear();
        return describe();
      case "discoverendpoint":
      case "discover":
      case "endpointfound":
        cmdDiscoverEndpoint(c);
        return describe();
      case "loseendpoint":
      case "endpointlost":
        cmdLoseEndpoint(c);
        return describe();
      case "incomingconnection":
      case "connectrequest":
        cmdIncomingConnection(c);
        return describe();
      case "accept":
      case "acceptconnection":
        cmdAccept(c);
        return describe();
      case "reject":
      case "rejectconnection":
        cmdReject(c);
        return describe();
      case "disconnect":
      case "disconnectendpoint":
        cmdDisconnect(c);
        return describe();
      case "receivepayload":
      case "payload":
        cmdReceivePayload(c);
        return describe();
      default:
        throw new IllegalArgumentException("Unknown nearby action: " + action);
    }
  }

  private void clear() {
    synchronized (lock) {
      advertising = false;
      advertisingServiceId = "";
      advertisingEndpointName = "";
      advertisingStrategy = "";
      advertisingCallback = null;
      advertisingLoader = null;
      discovering = false;
      discoveryServiceId = "";
      discoveryStrategy = "";
      discoveryCallback = null;
      discoveryLoader = null;
      discoveredEndpoints.clear();
      pendingConnections.clear();
      connectedEndpoints.clear();
      sentPayloads.clear();
    }
  }

  private void cmdDiscoverEndpoint(JSONObject c) throws JSONException {
    String endpointId = requireEndpointId(c);
    String endpointName = c.optString("endpointName", endpointId);
    String serviceId = c.optString("serviceId", "");
    Object cb = null;
    ClassLoader loader = null;
    String effectiveServiceId;
    synchronized (lock) {
      effectiveServiceId = serviceId.isEmpty() ? discoveryServiceId : serviceId;
      discoveredEndpoints.put(
          endpointId, new DiscoveredEndpoint(endpointId, endpointName, effectiveServiceId));
      if (discovering
          && discoveryCallback != null
          && (discoveryServiceId.isEmpty()
              || effectiveServiceId.isEmpty()
              || discoveryServiceId.equals(effectiveServiceId))) {
        cb = discoveryCallback;
        loader = discoveryLoader;
      }
    }
    if (cb != null) {
      dispatchEndpointFound(loader, cb, endpointId, effectiveServiceId, endpointName);
    }
  }

  private void cmdLoseEndpoint(JSONObject c) throws JSONException {
    String endpointId = requireEndpointId(c);
    Object cb = null;
    ClassLoader loader = null;
    synchronized (lock) {
      discoveredEndpoints.remove(endpointId);
      if (discovering && discoveryCallback != null) {
        cb = discoveryCallback;
        loader = discoveryLoader;
      }
    }
    if (cb != null) {
      dispatchEndpointLost(loader, cb, endpointId);
    }
  }

  private void cmdIncomingConnection(JSONObject c) throws JSONException {
    String endpointId = requireEndpointId(c);
    String endpointName = c.optString("endpointName", endpointId);
    String authDigits =
        c.has("authenticationDigits")
            ? c.getString("authenticationDigits")
            : c.optString("authToken", "1234");
    boolean autoAccept = c.optBoolean("autoAccept", false);
    Object cb;
    ClassLoader loader;
    PendingConnection pending;
    synchronized (lock) {
      cb = advertisingCallback;
      loader = advertisingLoader;
      pending = new PendingConnection(endpointId, endpointName, true, authDigits, cb, loader);
      pending.remoteAccepted = autoAccept;
      pendingConnections.put(endpointId, pending);
    }
    if (cb != null) {
      dispatchConnectionInitiated(loader, cb, pending);
    }
  }

  private void cmdAccept(JSONObject c) throws JSONException {
    String endpointId = requireEndpointId(c);
    Object cb = null;
    ClassLoader loader = null;
    boolean establish = false;
    synchronized (lock) {
      PendingConnection pending = pendingConnections.get(endpointId);
      if (pending != null) {
        pending.remoteAccepted = true;
        if (pending.localAccepted) {
          pendingConnections.remove(endpointId);
          connectedEndpoints.put(
              endpointId,
              new ConnectedEndpoint(
                  endpointId,
                  pending.endpointName,
                  pending.lifecycleCallback,
                  pending.payloadCallback,
                  pending.loader));
          cb = pending.lifecycleCallback;
          loader = pending.loader;
          establish = true;
        }
      }
    }
    if (establish && cb != null) {
      dispatchConnectionResult(loader, cb, endpointId, GmsNearbyTasks.STATUS_OK, "OK");
    }
  }

  private void cmdReject(JSONObject c) throws JSONException {
    String endpointId = requireEndpointId(c);
    PendingConnection removed;
    synchronized (lock) {
      removed = pendingConnections.remove(endpointId);
    }
    if (removed != null && removed.lifecycleCallback != null) {
      dispatchConnectionResult(
          removed.loader,
          removed.lifecycleCallback,
          endpointId,
          GmsNearbyTasks.STATUS_CONNECTION_REJECTED,
          "Connection rejected");
    }
  }

  private void cmdDisconnect(JSONObject c) throws JSONException {
    String endpointId = requireEndpointId(c);
    ConnectedEndpoint removed;
    synchronized (lock) {
      removed = connectedEndpoints.remove(endpointId);
      pendingConnections.remove(endpointId);
    }
    if (removed != null && removed.lifecycleCallback != null) {
      dispatchDisconnected(removed.loader, removed.lifecycleCallback, endpointId);
    }
  }

  private void cmdReceivePayload(JSONObject c) throws JSONException {
    String endpointId = requireEndpointId(c);
    byte[] bytes;
    if (c.has("base64")) {
      bytes = Base64.getDecoder().decode(c.getString("base64"));
    } else if (c.has("utf8")) {
      bytes = c.getString("utf8").getBytes(StandardCharsets.UTF_8);
    } else if (c.has("text")) {
      bytes = c.getString("text").getBytes(StandardCharsets.UTF_8);
    } else if (c.has("data")) {
      bytes = c.getString("data").getBytes(StandardCharsets.UTF_8);
    } else {
      bytes = new byte[0];
    }

    ConnectedEndpoint ep;
    synchronized (lock) {
      ep = connectedEndpoints.get(endpointId);
    }
    if (ep == null || ep.payloadCallback == null) {
      return;
    }
    ClassLoader loader =
        ep.loader != null ? ep.loader : ep.payloadCallback.getClass().getClassLoader();
    Object payload = newBytesPayload(loader, bytes);
    if (payload == null) {
      return;
    }
    long payloadId = extractPayloadId(payload);
    dispatchPayloadReceived(loader, ep.payloadCallback, endpointId, payload);
    dispatchPayloadTransferUpdate(
        loader,
        ep.payloadCallback,
        endpointId,
        payloadId,
        TRANSFER_STATUS_SUCCESS,
        bytes.length,
        bytes.length);
  }

  public JSONObject describe() throws JSONException {
    synchronized (lock) {
      JSONArray discovered = new JSONArray();
      for (DiscoveredEndpoint ep : discoveredEndpoints.values()) {
        discovered.put(
            new JSONObject()
                .put("endpointId", ep.endpointId)
                .put("endpointName", ep.endpointName)
                .put("serviceId", ep.serviceId));
      }
      JSONArray pending = new JSONArray();
      for (PendingConnection pc : pendingConnections.values()) {
        pending.put(
            new JSONObject()
                .put("endpointId", pc.endpointId)
                .put("endpointName", pc.endpointName)
                .put("incoming", pc.incoming)
                .put("localAccepted", pc.localAccepted)
                .put("remoteAccepted", pc.remoteAccepted));
      }
      JSONArray connected = new JSONArray();
      for (ConnectedEndpoint ep : connectedEndpoints.values()) {
        connected.put(
            new JSONObject()
                .put("endpointId", ep.endpointId)
                .put("endpointName", ep.endpointName));
      }
      JSONArray sent = new JSONArray();
      for (SentPayload sp : sentPayloads) {
        JSONObject item =
            new JSONObject()
                .put("endpointId", sp.endpointId)
                .put("payloadId", sp.payloadId)
                .put("type", payloadTypeName(sp.type))
                .put("size", sp.size);
        if (sp.base64 != null) {
          item.put("base64", sp.base64);
        }
        if (sp.filePath != null) {
          item.put("filePath", sp.filePath);
        }
        sent.put(item);
      }
      return new JSONObject()
          .put("advertising", advertising)
          .put("advertisingServiceId", advertisingServiceId)
          .put("advertisingEndpointName", advertisingEndpointName)
          .put("advertisingStrategy", advertisingStrategy)
          .put("discovering", discovering)
          .put("discoveryServiceId", discoveryServiceId)
          .put("discoveryStrategy", discoveryStrategy)
          .put("discoveredEndpoints", discovered)
          .put("pendingConnections", pending)
          .put("connectedEndpoints", connected)
          .put("sentPayloads", sent);
    }
  }

  private static String requireEndpointId(JSONObject c) throws JSONException {
    String id = c.optString("endpointId", "").trim();
    if (id.isEmpty()) {
      throw new IllegalArgumentException("nearby command requires endpointId");
    }
    return id;
  }

  private static String extractEndpointName(Object arg) {
    if (arg instanceof String) return (String) arg;
    if (arg instanceof byte[]) return new String((byte[]) arg, StandardCharsets.UTF_8);
    return "";
  }

  private static String extractStrategy(Object options) {
    if (options == null) return "";
    try {
      Method getStrategy = options.getClass().getMethod("getStrategy");
      Object strategy = getStrategy.invoke(options);
      return strategy != null ? strategy.toString() : "";
    } catch (ReflectiveOperationException e) {
      return "";
    }
  }

  private static List<String> extractEndpointIds(Object arg) {
    if (arg instanceof String) {
      return Collections.singletonList((String) arg);
    }
    if (arg instanceof List) {
      List<?> raw = (List<?>) arg;
      List<String> ids = new ArrayList<>(raw.size());
      for (Object item : raw) {
        if (item instanceof String) ids.add((String) item);
      }
      return ids;
    }
    return Collections.emptyList();
  }

  private static PayloadInfo extractPayloadInfo(Object payload) {
    long id = extractPayloadId(payload);
    int type = PAYLOAD_TYPE_BYTES;
    try {
      Object t = payload.getClass().getMethod("getType").invoke(payload);
      if (t instanceof Integer) type = (Integer) t;
    } catch (ReflectiveOperationException ignored) {
    }
    if (type == PAYLOAD_TYPE_BYTES) {
      try {
        byte[] bytes = (byte[]) payload.getClass().getMethod("asBytes").invoke(payload);
        if (bytes == null) bytes = new byte[0];
        return new PayloadInfo(
            id, type, bytes.length, Base64.getEncoder().encodeToString(bytes), null);
      } catch (ReflectiveOperationException ignored) {
        return new PayloadInfo(id, type, 0, "", null);
      }
    }
    if (type == PAYLOAD_TYPE_FILE) {
      long size = 0;
      String path = null;
      try {
        Object fileObj = payload.getClass().getMethod("asFile").invoke(payload);
        if (fileObj != null) {
          try {
            Object sz = fileObj.getClass().getMethod("getSize").invoke(fileObj);
            if (sz instanceof Long) size = (Long) sz;
          } catch (ReflectiveOperationException ignored) {
          }
          try {
            Object javaFile = fileObj.getClass().getMethod("asJavaFile").invoke(fileObj);
            if (javaFile instanceof File) {
              path = ((File) javaFile).getPath();
              if (size <= 0) size = ((File) javaFile).length();
            }
          } catch (ReflectiveOperationException ignored) {
          }
        }
      } catch (ReflectiveOperationException ignored) {
      }
      return new PayloadInfo(id, type, size, null, path);
    }
    return new PayloadInfo(id, type, -1, null, null);
  }

  private static long extractPayloadId(Object payload) {
    try {
      Object id = payload.getClass().getMethod("getId").invoke(payload);
      if (id instanceof Long) return (Long) id;
    } catch (ReflectiveOperationException ignored) {
    }
    return 0L;
  }

  private static String payloadTypeName(int type) {
    switch (type) {
      case PAYLOAD_TYPE_BYTES:
        return "BYTES";
      case PAYLOAD_TYPE_FILE:
        return "FILE";
      case PAYLOAD_TYPE_STREAM:
        return "STREAM";
      default:
        return "UNKNOWN(" + type + ")";
    }
  }

  private void dispatchEndpointFound(
      ClassLoader loader, Object callback, String endpointId, String serviceId, String name) {
    if (callback == null) return;
    main.execute(
        () -> {
          try {
            Object info = newDiscoveredEndpointInfo(loader, serviceId, name);
            if (info == null) return;
            Method m = findMethod(callback.getClass(), "onEndpointFound", 2);
            if (m != null) {
              m.setAccessible(true);
              m.invoke(callback, endpointId, info);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private void dispatchEndpointLost(ClassLoader loader, Object callback, String endpointId) {
    if (callback == null) return;
    main.execute(
        () -> {
          try {
            Method m = findMethod(callback.getClass(), "onEndpointLost", 1);
            if (m != null) {
              m.setAccessible(true);
              m.invoke(callback, endpointId);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private void dispatchConnectionInitiated(
      ClassLoader loader, Object callback, PendingConnection pending) {
    if (callback == null || pending == null) return;
    main.execute(
        () -> {
          synchronized (lock) {
            if (pendingConnections.get(pending.endpointId) != pending) {
              return;
            }
          }
          try {
            Object info =
                newConnectionInfo(
                    loader, pending.endpointName, pending.authDigits, pending.incoming);
            if (info == null) return;
            Method m = findMethod(callback.getClass(), "onConnectionInitiated", 2);
            if (m != null) {
              m.setAccessible(true);
              m.invoke(callback, pending.endpointId, info);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private void dispatchConnectionResult(
      ClassLoader loader, Object callback, String endpointId, int statusCode, String message) {
    if (callback == null) return;
    main.execute(
        () -> {
          try {
            Object resolution = newConnectionResolution(loader, statusCode, message);
            if (resolution == null) return;
            Method m = findMethod(callback.getClass(), "onConnectionResult", 2);
            if (m != null) {
              m.setAccessible(true);
              m.invoke(callback, endpointId, resolution);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private void dispatchDisconnected(ClassLoader loader, Object callback, String endpointId) {
    if (callback == null) return;
    main.execute(
        () -> {
          try {
            Method m = findMethod(callback.getClass(), "onDisconnected", 1);
            if (m != null) {
              m.setAccessible(true);
              m.invoke(callback, endpointId);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private void dispatchPayloadReceived(
      ClassLoader loader, Object callback, String endpointId, Object payload) {
    if (callback == null || payload == null) return;
    main.execute(
        () -> {
          try {
            Method m = findMethod(callback.getClass(), "onPayloadReceived", 2);
            if (m != null) {
              m.setAccessible(true);
              m.invoke(callback, endpointId, payload);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private void dispatchPayloadTransferUpdate(
      ClassLoader loader,
      Object callback,
      String endpointId,
      long payloadId,
      int status,
      long totalBytes,
      long bytesTransferred) {
    if (callback == null) return;
    main.execute(
        () -> {
          try {
            Object update =
                newPayloadTransferUpdate(loader, payloadId, status, totalBytes, bytesTransferred);
            if (update == null) return;
            Method m = findMethod(callback.getClass(), "onPayloadTransferUpdate", 2);
            if (m != null) {
              m.setAccessible(true);
              m.invoke(callback, endpointId, update);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private static Object newDiscoveredEndpointInfo(
      ClassLoader loader, String serviceId, String endpointName) {
    try {
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.nearby.connection.DiscoveredEndpointInfo", false, loader);
      try {
        Constructor<?> ctor = cls.getDeclaredConstructor(String.class, String.class);
        ctor.setAccessible(true);
        return ctor.newInstance(serviceId, endpointName);
      } catch (NoSuchMethodException ignored) {
      }
      try {
        Constructor<?> ctor = cls.getDeclaredConstructor(String.class, byte[].class);
        ctor.setAccessible(true);
        return ctor.newInstance(serviceId, endpointName.getBytes(StandardCharsets.UTF_8));
      } catch (NoSuchMethodException ignored) {
      }
      return null;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object newConnectionInfo(
      ClassLoader loader, String endpointName, String authDigits, boolean incoming) {
    try {
      Class<?> cls =
          Class.forName("com.google.android.gms.nearby.connection.ConnectionInfo", false, loader);
      byte[] rawToken = authDigits.getBytes(StandardCharsets.UTF_8);
      try {
        Constructor<?> ctor =
            cls.getDeclaredConstructor(String.class, String.class, byte[].class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(endpointName, authDigits, rawToken, incoming);
      } catch (NoSuchMethodException ignored) {
      }
      try {
        Constructor<?> ctor =
            cls.getDeclaredConstructor(String.class, String.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(endpointName, authDigits, incoming);
      } catch (NoSuchMethodException ignored) {
      }
      try {
        Constructor<?> ctor =
            cls.getDeclaredConstructor(
                String.class,
                String.class,
                String.class,
                byte[].class,
                boolean.class,
                boolean.class,
                byte[].class);
        ctor.setAccessible(true);
        return ctor.newInstance(
            endpointName,
            authDigits,
            authDigits,
            rawToken,
            incoming,
            true,
            endpointName.getBytes(StandardCharsets.UTF_8));
      } catch (NoSuchMethodException ignored) {
      }
      return null;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object newConnectionResolution(
      ClassLoader loader, int statusCode, String message) {
    try {
      Object status = GmsNearbyTasks.status(loader, statusCode, message);
      Class<?> statusClass =
          Class.forName("com.google.android.gms.common.api.Status", false, loader);
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.nearby.connection.ConnectionResolution", false, loader);
      Constructor<?> ctor = cls.getDeclaredConstructor(statusClass);
      ctor.setAccessible(true);
      return ctor.newInstance(status);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object newBytesPayload(ClassLoader loader, byte[] bytes) {
    try {
      Class<?> cls =
          Class.forName("com.google.android.gms.nearby.connection.Payload", false, loader);
      Method fromBytes = cls.getMethod("fromBytes", byte[].class);
      fromBytes.setAccessible(true);
      return fromBytes.invoke(null, new Object[] {bytes});
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object newPayloadTransferUpdate(
      ClassLoader loader, long payloadId, int status, long totalBytes, long bytesTransferred) {
    try {
      try {
        Class<?> builderCls =
            Class.forName(
                "com.google.android.gms.nearby.connection.PayloadTransferUpdate$Builder",
                false,
                loader);
        Object builder = builderCls.getDeclaredConstructor().newInstance();
        builderCls.getMethod("setPayloadId", long.class).invoke(builder, payloadId);
        builderCls.getMethod("setStatus", int.class).invoke(builder, status);
        builderCls.getMethod("setTotalBytes", long.class).invoke(builder, totalBytes);
        builderCls.getMethod("setBytesTransferred", long.class).invoke(builder, bytesTransferred);
        return builderCls.getMethod("build").invoke(builder);
      } catch (ReflectiveOperationException ignored) {
      }
      Class<?> cls =
          Class.forName(
              "com.google.android.gms.nearby.connection.PayloadTransferUpdate", false, loader);
      Constructor<?> ctor =
          cls.getDeclaredConstructor(long.class, int.class, long.class, long.class);
      ctor.setAccessible(true);
      return ctor.newInstance(payloadId, status, totalBytes, bytesTransferred);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Method findMethod(Class<?> cls, String name, int paramCount) {
    for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
      for (Method m : cur.getDeclaredMethods()) {
        if (m.getName().equals(name) && m.getParameterCount() == paramCount) {
          return m;
        }
      }
    }
    return null;
  }

  private static final class DiscoveredEndpoint {
    final String endpointId;
    final String endpointName;
    final String serviceId;

    DiscoveredEndpoint(String endpointId, String endpointName, String serviceId) {
      this.endpointId = endpointId;
      this.endpointName = endpointName;
      this.serviceId = serviceId;
    }
  }

  private static final class PendingConnection {
    final String endpointId;
    final String endpointName;
    final boolean incoming;
    final String authDigits;
    final Object lifecycleCallback;
    final ClassLoader loader;
    Object payloadCallback;
    boolean localAccepted;
    boolean remoteAccepted;

    PendingConnection(
        String endpointId,
        String endpointName,
        boolean incoming,
        String authDigits,
        Object lifecycleCallback,
        ClassLoader loader) {
      this.endpointId = endpointId;
      this.endpointName = endpointName;
      this.incoming = incoming;
      this.authDigits = authDigits;
      this.lifecycleCallback = lifecycleCallback;
      this.loader = loader;
    }
  }

  private static final class ConnectedEndpoint {
    final String endpointId;
    final String endpointName;
    final Object lifecycleCallback;
    final Object payloadCallback;
    final ClassLoader loader;

    ConnectedEndpoint(
        String endpointId,
        String endpointName,
        Object lifecycleCallback,
        Object payloadCallback,
        ClassLoader loader) {
      this.endpointId = endpointId;
      this.endpointName = endpointName;
      this.lifecycleCallback = lifecycleCallback;
      this.payloadCallback = payloadCallback;
      this.loader = loader;
    }
  }

  private static final class PayloadInfo {
    final long payloadId;
    final int type;
    final long size;
    final String base64;
    final String filePath;

    PayloadInfo(long payloadId, int type, long size, String base64, String filePath) {
      this.payloadId = payloadId;
      this.type = type;
      this.size = size;
      this.base64 = base64;
      this.filePath = filePath;
    }
  }

  private static final class SentPayload {
    final String endpointId;
    final long payloadId;
    final int type;
    final long size;
    final String base64;
    final String filePath;

    SentPayload(
        String endpointId, long payloadId, int type, long size, String base64, String filePath) {
      this.endpointId = endpointId;
      this.payloadId = payloadId;
      this.type = type;
      this.size = size;
      this.base64 = base64;
      this.filePath = filePath;
    }
  }
}
