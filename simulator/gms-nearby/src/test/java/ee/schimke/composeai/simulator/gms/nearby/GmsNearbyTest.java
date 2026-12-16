package ee.schimke.composeai.simulator.gms.nearby;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import com.google.android.gms.tasks.Task;
import ee.schimke.composeai.simulator.PlayServices;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Queue;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsNearbyTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsNearby nearby;
  private ConnectionsClient client;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    nearby = GmsNearby.installForTest(queue::add);
    client = (ConnectionsClient) nearby.createConnectionsClient(getClass().getClassLoader());
  }

  @After
  public void tearDown() {
    GmsNearby.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void advertisingAndIncomingConnectionLifecycle() throws Exception {
    assertNotNull(client);
    assertTrue(PlayServices.isSimulatedApi(client));

    List<String> initiated = new ArrayList<>();
    List<Boolean> incomingFlags = new ArrayList<>();
    List<String> authDigits = new ArrayList<>();
    List<Integer> results = new ArrayList<>();
    List<String> disconnected = new ArrayList<>();

    ConnectionLifecycleCallback lifecycle =
        new ConnectionLifecycleCallback() {
          @Override
          public void onConnectionInitiated(String endpointId, ConnectionInfo info) {
            initiated.add(endpointId + ":" + info.getEndpointName());
            incomingFlags.add(info.isIncomingConnection());
            authDigits.add(info.getAuthenticationDigits());
          }

          @Override
          public void onConnectionResult(String endpointId, ConnectionResolution result) {
            results.add(result.getStatus().getStatusCode());
          }

          @Override
          public void onDisconnected(String endpointId) {
            disconnected.add(endpointId);
          }
        };

    AdvertisingOptions options =
        new AdvertisingOptions.Builder().setStrategy(Strategy.P2P_STAR).build();
    Task<Void> start = client.startAdvertising("HostPhone", "com.example.chat", lifecycle, options);
    assertFalse(start.isComplete());
    drain();
    assertTrue(start.isSuccessful());

    JSONObject state = nearby.command(new JSONObject().put("action", "state"));
    assertTrue(state.getBoolean("advertising"));
    assertEquals("HostPhone", state.getString("advertisingEndpointName"));
    assertEquals("com.example.chat", state.getString("advertisingServiceId"));
    assertEquals("P2P_STAR", state.getString("advertisingStrategy"));

    // Second startAdvertising fails with STATUS_ALREADY_ADVERTISING.
    Task<Void> dup = client.startAdvertising("HostPhone", "com.example.chat", lifecycle, options);
    drain();
    assertFalse(dup.isSuccessful());
    assertEquals(
        GmsNearbyTasks.STATUS_ALREADY_ADVERTISING,
        ((ApiException) dup.getException()).getStatusCode());

    // Incoming connection from remote peer.
    nearby.command(
        new JSONObject()
            .put("action", "incomingConnection")
            .put("endpointId", "peer-1")
            .put("endpointName", "GuestTablet")
            .put("authenticationDigits", "4321"));
    drain();
    assertEquals(Arrays.asList("peer-1:GuestTablet"), initiated);
    assertEquals(Arrays.asList(Boolean.TRUE), incomingFlags);
    assertEquals(Arrays.asList("4321"), authDigits);

    // Local accept followed by remote accept establishes the connection.
    PayloadCallback payloadCb =
        new PayloadCallback() {
          @Override
          public void onPayloadReceived(String endpointId, Payload payload) {}

          @Override
          public void onPayloadTransferUpdate(String endpointId, PayloadTransferUpdate update) {}
        };
    Task<Void> accept = client.acceptConnection("peer-1", payloadCb);
    drain();
    assertTrue(accept.isSuccessful());
    assertTrue(results.isEmpty());

    nearby.command(new JSONObject().put("action", "accept").put("endpointId", "peer-1"));
    drain();
    assertEquals(Arrays.asList(GmsNearbyTasks.STATUS_OK), results);
    assertEquals(1, nearby.describe().getJSONArray("connectedEndpoints").length());

    // Remote disconnect notifies onDisconnected.
    nearby.command(new JSONObject().put("action", "disconnect").put("endpointId", "peer-1"));
    drain();
    assertEquals(Arrays.asList("peer-1"), disconnected);
    assertEquals(0, nearby.describe().getJSONArray("connectedEndpoints").length());

    client.stopAdvertising();
    assertFalse(nearby.describe().getBoolean("advertising"));
  }

  @Test
  public void discoveryAndOutgoingConnectionAcceptRejectDisconnect() throws Exception {
    List<String> found = new ArrayList<>();
    List<String> lost = new ArrayList<>();

    EndpointDiscoveryCallback discoveryCb =
        new EndpointDiscoveryCallback() {
          @Override
          public void onEndpointFound(String endpointId, DiscoveredEndpointInfo info) {
            found.add(endpointId + ":" + info.getEndpointName() + ":" + info.getServiceId());
          }

          @Override
          public void onEndpointLost(String endpointId) {
            lost.add(endpointId);
          }
        };

    DiscoveryOptions options =
        new DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build();
    Task<Void> start = client.startDiscovery("com.example.mesh", discoveryCb, options);
    drain();
    assertTrue(start.isSuccessful());
    assertTrue(nearby.describe().getBoolean("discovering"));
    assertEquals("P2P_CLUSTER", nearby.describe().getString("discoveryStrategy"));

    nearby.command(
        new JSONObject()
            .put("action", "discoverEndpoint")
            .put("endpointId", "ep-42")
            .put("endpointName", "WatchPeer")
            .put("serviceId", "com.example.mesh"));
    drain();
    assertEquals(Arrays.asList("ep-42:WatchPeer:com.example.mesh"), found);
    assertEquals(1, nearby.describe().getJSONArray("discoveredEndpoints").length());

    List<Boolean> incomingFlags = new ArrayList<>();
    List<Integer> statusCodes = new ArrayList<>();
    ConnectionLifecycleCallback lifecycle =
        new ConnectionLifecycleCallback() {
          @Override
          public void onConnectionInitiated(String endpointId, ConnectionInfo info) {
            incomingFlags.add(info.isIncomingConnection());
          }

          @Override
          public void onConnectionResult(String endpointId, ConnectionResolution result) {
            statusCodes.add(result.getStatus().getStatusCode());
          }

          @Override
          public void onDisconnected(String endpointId) {}
        };

    // Outgoing request -> local reject.
    Task<Void> req1 = client.requestConnection("MyPhone", "ep-42", lifecycle);
    drain();
    assertTrue(req1.isSuccessful());
    assertEquals(Arrays.asList(Boolean.FALSE), incomingFlags);

    Task<Void> rej = client.rejectConnection("ep-42");
    drain();
    assertTrue(rej.isSuccessful());
    assertEquals(Arrays.asList(GmsNearbyTasks.STATUS_CONNECTION_REJECTED), statusCodes);

    // Outgoing request -> local accept, remote reject.
    client.requestConnection("MyPhone", "ep-42", lifecycle);
    drain();
    client.acceptConnection("ep-42", null);
    drain();
    nearby.command(new JSONObject().put("action", "reject").put("endpointId", "ep-42"));
    drain();
    assertEquals(
        Arrays.asList(
            GmsNearbyTasks.STATUS_CONNECTION_REJECTED, GmsNearbyTasks.STATUS_CONNECTION_REJECTED),
        statusCodes);

    // Outgoing request -> remote accepts first, then local accepts -> immediately connected.
    client.requestConnection("MyPhone", "ep-42", lifecycle);
    drain();
    nearby.command(new JSONObject().put("action", "accept").put("endpointId", "ep-42"));
    drain();
    assertEquals(2, statusCodes.size());
    client.acceptConnection("ep-42", null);
    drain();
    assertEquals(
        Arrays.asList(
            GmsNearbyTasks.STATUS_CONNECTION_REJECTED,
            GmsNearbyTasks.STATUS_CONNECTION_REJECTED,
            GmsNearbyTasks.STATUS_OK),
        statusCodes);
    assertEquals(1, nearby.describe().getJSONArray("connectedEndpoints").length());

    client.disconnectFromEndpoint("ep-42");
    assertEquals(0, nearby.describe().getJSONArray("connectedEndpoints").length());

    nearby.command(new JSONObject().put("action", "loseEndpoint").put("endpointId", "ep-42"));
    drain();
    assertEquals(Arrays.asList("ep-42"), lost);
    assertEquals(0, nearby.describe().getJSONArray("discoveredEndpoints").length());

    client.stopDiscovery();
    assertFalse(nearby.describe().getBoolean("discovering"));
  }

  @Test
  public void payloadSendAndReceiveBytesFileStream() throws Exception {
    List<Payload> received = new ArrayList<>();
    List<PayloadTransferUpdate> updates = new ArrayList<>();

    PayloadCallback payloadCb =
        new PayloadCallback() {
          @Override
          public void onPayloadReceived(String endpointId, Payload payload) {
            received.add(payload);
          }

          @Override
          public void onPayloadTransferUpdate(String endpointId, PayloadTransferUpdate update) {
            updates.add(update);
          }
        };
    ConnectionLifecycleCallback lifecycle =
        new ConnectionLifecycleCallback() {
          @Override
          public void onConnectionInitiated(String endpointId, ConnectionInfo info) {}

          @Override
          public void onConnectionResult(String endpointId, ConnectionResolution result) {}

          @Override
          public void onDisconnected(String endpointId) {}
        };

    // Connect ep-1 and ep-2.
    for (String id : Arrays.asList("ep-1", "ep-2")) {
      client.requestConnection("Local", id, lifecycle);
      drain();
      client.acceptConnection(id, payloadCb);
      nearby.command(new JSONObject().put("action", "accept").put("endpointId", id));
      drain();
    }

    // Send BYTES payload.
    byte[] msg = "hello nearby".getBytes(StandardCharsets.UTF_8);
    Task<Void> sendBytes = client.sendPayload("ep-1", Payload.fromBytes(msg));
    drain();
    assertTrue(sendBytes.isSuccessful());
    assertEquals(1, updates.size());
    assertEquals(PayloadTransferUpdate.Status.SUCCESS, updates.get(0).getStatus());
    assertEquals(msg.length, updates.get(0).getTotalBytes());

    // Send FILE payload to both endpoints.
    File tmp = File.createTempFile("nearby-test", ".bin");
    tmp.deleteOnExit();
    try (FileOutputStream fos = new FileOutputStream(tmp)) {
      fos.write(new byte[] {1, 2, 3, 4, 5});
    }
    Task<Void> sendFile = client.sendPayload(Arrays.asList("ep-1", "ep-2"), Payload.fromFile(tmp));
    drain();
    assertTrue(sendFile.isSuccessful());

    // Send STREAM payload.
    Task<Void> sendStream =
        client.sendPayload(
            "ep-1", Payload.fromStream(new ByteArrayInputStream(new byte[] {9, 8, 7})));
    drain();
    assertTrue(sendStream.isSuccessful());

    JSONArray sent = nearby.describe().getJSONArray("sentPayloads");
    assertEquals(4, sent.length());
    assertEquals("BYTES", sent.getJSONObject(0).getString("type"));
    assertEquals(Base64.getEncoder().encodeToString(msg), sent.getJSONObject(0).getString("base64"));
    assertEquals("FILE", sent.getJSONObject(1).getString("type"));
    assertEquals(5L, sent.getJSONObject(1).getLong("size"));
    assertEquals(tmp.getPath(), sent.getJSONObject(1).getString("filePath"));
    assertEquals("STREAM", sent.getJSONObject(3).getString("type"));

    // Sending to an unknown endpoint fails.
    Task<Void> badSend = client.sendPayload("missing", Payload.fromBytes(msg));
    drain();
    assertFalse(badSend.isSuccessful());
    assertEquals(
        GmsNearbyTasks.STATUS_ENDPOINT_UNKNOWN,
        ((ApiException) badSend.getException()).getStatusCode());

    // Receive UTF-8 payload via control command.
    nearby.command(
        new JSONObject()
            .put("action", "receivePayload")
            .put("endpointId", "ep-1")
            .put("utf8", "ping!"));
    drain();
    assertEquals(1, received.size());
    assertEquals(Payload.Type.BYTES, received.get(0).getType());
    assertArrayEquals("ping!".getBytes(StandardCharsets.UTF_8), received.get(0).asBytes());

    // Receive base64 payload via control command.
    byte[] raw = new byte[] {0x01, 0x02, (byte) 0xFF};
    nearby.command(
        new JSONObject()
            .put("action", "receivePayload")
            .put("endpointId", "ep-1")
            .put("base64", Base64.getEncoder().encodeToString(raw)));
    drain();
    assertEquals(2, received.size());
    assertArrayEquals(raw, received.get(1).asBytes());

    // Clear resets all state.
    JSONObject cleared = nearby.command(new JSONObject().put("action", "clear"));
    assertEquals(0, cleared.getJSONArray("connectedEndpoints").length());
    assertEquals(0, cleared.getJSONArray("sentPayloads").length());
  }

  @Test
  public void playServicesUnavailableFailsTasks() {
    PlayServices.set(PlayServices.State.NONE);

    Task<Void> adv =
        client.startAdvertising(
            "Host", "svc", null, new AdvertisingOptions.Builder().build());
    Task<Void> disc =
        client.startDiscovery("svc", null, new DiscoveryOptions.Builder().build());
    Task<Void> req = client.requestConnection("Host", "ep-1", null);
    Task<Void> acc = client.acceptConnection("ep-1", null);
    Task<Void> rej = client.rejectConnection("ep-1");
    Task<Void> send = client.sendPayload("ep-1", Payload.fromBytes(new byte[] {1}));
    Task<Void> cancel = client.cancelPayload(1L);
    drain();

    for (Task<Void> t : Arrays.asList(adv, disc, req, acc, rej, send, cancel)) {
      assertFalse(t.isSuccessful());
      assertTrue(t.getException() instanceof ApiException);
    }
  }

  @Test
  public void disconnectCancelsQueuedConnectionInitiation() throws Exception {
    List<String> initiated = new ArrayList<>();
    ConnectionLifecycleCallback lifecycle =
        new ConnectionLifecycleCallback() {
          @Override
          public void onConnectionInitiated(String endpointId, ConnectionInfo info) {
            initiated.add(endpointId);
          }

          @Override
          public void onConnectionResult(String endpointId, ConnectionResolution result) {}

          @Override
          public void onDisconnected(String endpointId) {}
        };

    Task<Void> req = client.requestConnection("MyPhone", "ep-cancel", lifecycle);
    // Cancel before the main looper drains the queued onConnectionInitiated callback.
    client.disconnectFromEndpoint("ep-cancel");
    drain();

    assertTrue(req.isSuccessful());
    assertTrue(initiated.isEmpty());
    assertEquals(0, nearby.describe().getJSONArray("pendingConnections").length());
  }

  @Test
  public void stopAllEndpointsClearsDiscoveredEndpoints() throws Exception {
    List<String> firstFound = new ArrayList<>();
    EndpointDiscoveryCallback firstCb =
        new EndpointDiscoveryCallback() {
          @Override
          public void onEndpointFound(String endpointId, DiscoveredEndpointInfo info) {
            firstFound.add(endpointId);
          }

          @Override
          public void onEndpointLost(String endpointId) {}
        };

    DiscoveryOptions options =
        new DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build();
    client.startDiscovery("com.example.mesh", firstCb, options);
    drain();
    nearby.command(
        new JSONObject()
            .put("action", "discoverEndpoint")
            .put("endpointId", "ep-stale")
            .put("endpointName", "StalePeer")
            .put("serviceId", "com.example.mesh"));
    drain();
    assertEquals(Arrays.asList("ep-stale"), firstFound);
    assertEquals(1, nearby.describe().getJSONArray("discoveredEndpoints").length());

    client.stopDiscovery();
    client.stopAllEndpoints();
    assertEquals(0, nearby.describe().getJSONArray("discoveredEndpoints").length());

    List<String> secondFound = new ArrayList<>();
    EndpointDiscoveryCallback secondCb =
        new EndpointDiscoveryCallback() {
          @Override
          public void onEndpointFound(String endpointId, DiscoveredEndpointInfo info) {
            secondFound.add(endpointId);
          }

          @Override
          public void onEndpointLost(String endpointId) {}
        };
    client.startDiscovery("com.example.mesh", secondCb, options);
    drain();
    assertTrue(secondFound.isEmpty());
  }

  @Test
  public void sendPayloadListDeliversToConnectedAndSkipsDisconnected() throws Exception {
    List<String> updatedEndpoints = new ArrayList<>();
    PayloadCallback payloadCb =
        new PayloadCallback() {
          @Override
          public void onPayloadReceived(String endpointId, Payload payload) {}

          @Override
          public void onPayloadTransferUpdate(String endpointId, PayloadTransferUpdate update) {
            updatedEndpoints.add(endpointId);
          }
        };
    ConnectionLifecycleCallback lifecycle =
        new ConnectionLifecycleCallback() {
          @Override
          public void onConnectionInitiated(String endpointId, ConnectionInfo info) {}

          @Override
          public void onConnectionResult(String endpointId, ConnectionResolution result) {}

          @Override
          public void onDisconnected(String endpointId) {}
        };

    client.requestConnection("Local", "ep-connected", lifecycle);
    drain();
    client.acceptConnection("ep-connected", payloadCb);
    nearby.command(new JSONObject().put("action", "accept").put("endpointId", "ep-connected"));
    drain();

    byte[] msg = "partial-broadcast".getBytes(StandardCharsets.UTF_8);
    Task<Void> send =
        client.sendPayload(
            Arrays.asList("ep-connected", "ep-disconnected"), Payload.fromBytes(msg));
    drain();
    assertTrue(send.isSuccessful());
    assertEquals(Arrays.asList("ep-connected"), updatedEndpoints);

    JSONArray sent = nearby.describe().getJSONArray("sentPayloads");
    assertEquals(1, sent.length());
    assertEquals("ep-connected", sent.getJSONObject(0).getString("endpointId"));

    // Fails with STATUS_ENDPOINT_UNKNOWN only when no requested endpoints are connected.
    Task<Void> noneConnected =
        client.sendPayload(
            Arrays.asList("ep-disconnected", "ep-missing"), Payload.fromBytes(msg));
    drain();
    assertFalse(noneConnected.isSuccessful());
    assertEquals(
        GmsNearbyTasks.STATUS_ENDPOINT_UNKNOWN,
        ((ApiException) noneConnected.getException()).getStatusCode());
  }

  @Test
  public void advertisingAndDiscoveringAskForPermissionsInPlayServicesOrder() {
    java.util.Set<String> granted = new java.util.HashSet<>();
    List<String> advertise = new ArrayList<>();
    for (String missing; (missing = GmsNearby.missingPermission(true, 37, granted::contains)) != null; ) {
      advertise.add(missing);
      granted.add(missing);
    }
    assertEquals(
        Arrays.asList("ACCESS_WIFI_STATE", "CHANGE_WIFI_STATE", "BLUETOOTH_ADVERTISE"), advertise);

    granted.clear();
    List<String> discover = new ArrayList<>();
    for (String missing; (missing = GmsNearby.missingPermission(false, 37, granted::contains)) != null; ) {
      discover.add(missing);
      granted.add(missing);
    }
    assertEquals(
        Arrays.asList(
            "ACCESS_WIFI_STATE",
            "CHANGE_WIFI_STATE",
            "NEARBY_WIFI_DEVICES",
            "BLUETOOTH_SCAN",
            "ACCESS_COARSE_LOCATION",
            "ACCESS_FINE_LOCATION"),
        discover);

    // Before Android 12 there are no Bluetooth or nearby Wi-Fi runtime permissions to ask for.
    granted.clear();
    granted.add("ACCESS_WIFI_STATE");
    granted.add("CHANGE_WIFI_STATE");
    assertEquals(null, GmsNearby.missingPermission(true, 30, granted::contains));
    assertEquals("ACCESS_COARSE_LOCATION", GmsNearby.missingPermission(false, 30, granted::contains));
  }

  @Test
  public void aMissingPermissionFailsWithItsConnectionsStatusCode() {
    Task<?> task = (Task<?>) nearby.missingPermissionFailure(getClass().getClassLoader(), "BLUETOOTH_SCAN");
    drain();
    ApiException e = (ApiException) task.getException();
    assertEquals(8037, e.getStatusCode());
    assertEquals("8037: MISSING_PERMISSION_BLUETOOTH_SCAN", e.getMessage());
  }
}
