package ee.schimke.composeai.simulator.gms.home;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Activity;
import android.content.IntentSender;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.home.matter.commissioning.CommissioningClient;
import com.google.android.gms.home.matter.commissioning.CommissioningRequest;
import com.google.android.gms.home.matter.commissioning.CommissioningResult;
import com.google.android.gms.home.matter.commissioning.DeviceInfo;
import com.google.android.gms.home.matter.commissioning.ShareDeviceRequest;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.threadnetwork.IntentSenderResult;
import com.google.android.gms.threadnetwork.ThreadBorderAgent;
import com.google.android.gms.threadnetwork.ThreadNetworkClient;
import com.google.android.gms.threadnetwork.ThreadNetworkCredentials;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsHomeTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsHome home;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    home = GmsHome.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    GmsHome.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void matterCommissioningAndShareRespectOutcomes() throws Exception {
    CommissioningClient client = (CommissioningClient) home.createCommissioningClient(loader);
    assertNotNull(client);
    assertTrue(PlayServices.isSimulatedApi(client));

    CommissioningRequest req =
        new CommissioningRequest("Kitchen Lamp", new DeviceInfo(0x1234, 0x5678));
    Task<IntentSender> task = client.commissionDevice(req);
    assertFalse(task.isComplete());
    drain();
    assertTrue(task.isSuccessful());
    assertEquals(1, home.devicesSnapshot().size());
    GmsHome.MatterDevice device = home.devicesSnapshot().get(0);
    assertEquals("Kitchen Lamp", device.deviceName);
    assertEquals(0x1234, device.vendorId);
    assertEquals(0x5678, device.productId);

    CommissioningResult parsed =
        (CommissioningResult) home.fromIntentSenderResult(loader, Activity.RESULT_OK, null);
    assertNotNull(parsed);
    assertEquals("Kitchen Lamp", parsed.getDeviceName());
    assertEquals("Living Room", parsed.getRoomName());
    assertEquals(0x1234, parsed.getCommissionedDeviceDescriptor().getVendorId());
    assertEquals(0x5678, parsed.getCommissionedDeviceDescriptor().getProductId());

    Task<IntentSender> shareTask = client.shareDevice(new ShareDeviceRequest("Kitchen Lamp"));
    drain();
    assertTrue(shareTask.isSuccessful());
    assertEquals(1, home.shareCount());

    home.command(new JSONObject().put("action", "commissionOutcome").put("outcome", "canceled"));
    Task<IntentSender> canceled = client.commissionDevice(req);
    drain();
    assertFalse(canceled.isSuccessful());
    assertEquals(
        GmsHomeTasks.STATUS_CANCELED, ((ApiException) canceled.getException()).getStatusCode());

    try {
      home.fromIntentSenderResult(loader, Activity.RESULT_CANCELED, null);
      fail("Expected ApiException on RESULT_CANCELED");
    } catch (ApiException expected) {
      assertEquals(GmsHomeTasks.STATUS_CANCELED, expected.getStatusCode());
    }

    home.command(new JSONObject().put("commissionOutcome", "error"));
    Task<IntentSender> errored = client.shareDevice(new ShareDeviceRequest("Kitchen Lamp"));
    drain();
    assertFalse(errored.isSuccessful());
    assertEquals(
        GmsHomeTasks.STATUS_ERROR, ((ApiException) errored.getException()).getStatusCode());
  }

  @Test
  public void threadCredentialsAddCheckGetAndRemove() throws Exception {
    ThreadNetworkClient client = (ThreadNetworkClient) home.createThreadNetworkClient(loader);
    assertNotNull(client);
    assertTrue(PlayServices.isSimulatedApi(client));

    byte[] agentId1 = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
    byte[] agentId2 = new byte[] {0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18};
    byte[] dataset1 = new byte[] {0x0e, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01};
    byte[] dataset2 = new byte[] {0x0e, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02};
    ThreadBorderAgent agent1 = new ThreadBorderAgent(agentId1);
    ThreadBorderAgent agent2 = new ThreadBorderAgent(agentId2);
    ThreadNetworkCredentials creds1 = new ThreadNetworkCredentials(dataset1, "HomeThread");
    ThreadNetworkCredentials creds2 = new ThreadNetworkCredentials(dataset2, "GuestThread");

    // No preferred credentials stored yet -> PREFERRED_CREDENTIALS_NOT_FOUND (-1).
    Task<Integer> beforeAdd = client.isPreferredCredentials(creds1);
    drain();
    assertTrue(beforeAdd.isSuccessful());
    assertEquals(Integer.valueOf(-1), beforeAdd.getResult());
    assertEquals(
        Integer.valueOf(GmsHome.PREFERRED_CREDENTIALS_NOT_FOUND), beforeAdd.getResult());

    Task<Void> added = client.addCredentials(agent1, creds1);
    Task<Void> addedSecond = client.addCredentials(agent2, creds2);
    drain();
    assertTrue(added.isSuccessful());
    assertTrue(addedSecond.isSuccessful());
    assertArrayEquals(dataset1, home.preferredThreadDatasetCopy());

    Task<IntentSenderResult> prefTask = client.getPreferredCredentials();
    drain();
    assertTrue(prefTask.isSuccessful());
    assertNotNull(prefTask.getResult());

    Task<Integer> isPref1 = client.isPreferredCredentials(creds1);
    Task<Integer> isPref2 = client.isPreferredCredentials(creds2);
    drain();
    assertEquals(Integer.valueOf(1), isPref1.getResult());
    assertEquals(Integer.valueOf(GmsHome.PREFERRED_CREDENTIALS_MATCHED), isPref1.getResult());
    assertEquals(Integer.valueOf(0), isPref2.getResult());
    assertEquals(Integer.valueOf(GmsHome.PREFERRED_CREDENTIALS_NOT_MATCHED), isPref2.getResult());

    Task<List<ThreadNetworkCredentials>> allTask = client.getAllCredentials();
    drain();
    assertTrue(allTask.isSuccessful());
    assertEquals(2, allTask.getResult().size());
    assertArrayEquals(dataset1, allTask.getResult().get(0).getActiveOperationalDataset());

    // Removing the first border agent removes its entry but preserves preferred credentials.
    Task<Void> removed = client.removeCredentials(agent1);
    drain();
    assertTrue(removed.isSuccessful());
    assertEquals(1, home.threadCredentialsSnapshot().size());
    assertArrayEquals(dataset1, home.preferredThreadDatasetCopy());

    Task<Integer> afterRemoveFirst = client.isPreferredCredentials(creds1);
    Task<Integer> afterRemoveSecond = client.isPreferredCredentials(creds2);
    drain();
    assertEquals(Integer.valueOf(1), afterRemoveFirst.getResult());
    assertEquals(Integer.valueOf(0), afterRemoveSecond.getResult());

    // Removing the last border agent also leaves preferred credentials intact.
    Task<Void> removedLast = client.removeCredentials(agent2);
    drain();
    assertTrue(removedLast.isSuccessful());
    assertTrue(home.threadCredentialsSnapshot().isEmpty());
    assertArrayEquals(dataset1, home.preferredThreadDatasetCopy());

    Task<Integer> afterRemoveAll = client.isPreferredCredentials(creds1);
    drain();
    assertEquals(Integer.valueOf(1), afterRemoveAll.getResult());

    // Explicit clearThreadCredentials clears preferred credentials -> NOT_FOUND (-1).
    home.command(new JSONObject().put("action", "clearThreadCredentials"));
    assertNull(home.preferredThreadDatasetCopy());
    Task<Integer> afterClear = client.isPreferredCredentials(creds1);
    drain();
    assertEquals(Integer.valueOf(-1), afterClear.getResult());
    assertEquals(
        Integer.valueOf(GmsHome.PREFERRED_CREDENTIALS_NOT_FOUND), afterClear.getResult());
  }

  @Test
  public void threadIntentSenderResultDataParsesSimulatedDataset() throws Exception {
    byte[] dataset = new byte[] {0x0e, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01};
    android.content.Intent withDataset = fakeIntent(GmsHome.EXTRA_THREAD_DATASET, dataset);

    ThreadNetworkCredentials parsed =
        (ThreadNetworkCredentials)
            invokeShadowFromIntentSenderResultData(withDataset);
    assertNotNull(parsed);
    assertArrayEquals(dataset, parsed.getActiveOperationalDataset());

    try {
      invokeShadowFromIntentSenderResultData(null);
      fail("Expected IllegalArgumentException for null intent");
    } catch (IllegalArgumentException expected) {
    }

    android.content.Intent withoutDataset = fakeIntent("other_extra", dataset);
    try {
      invokeShadowFromIntentSenderResultData(withoutDataset);
      fail("Expected IllegalArgumentException when dataset extra is missing");
    } catch (IllegalArgumentException expected) {
    }
  }

  private static Object invokeShadowFromIntentSenderResultData(android.content.Intent intent)
      throws Exception {
    java.lang.reflect.Method m =
        ee.schimke.composeai.simulator.shadows.gms.ShadowThreadNetworkCredentials.class
            .getDeclaredMethod("fromIntentSenderResultData", android.content.Intent.class);
    m.setAccessible(true);
    try {
      return m.invoke(null, intent);
    } catch (java.lang.reflect.InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException) {
        throw (RuntimeException) e.getCause();
      }
      throw e;
    }
  }

  private static android.content.Intent fakeIntent(String key, byte[] value) throws Exception {
    java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    f.setAccessible(true);
    sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
    FakeByteExtraIntent intent =
        (FakeByteExtraIntent) unsafe.allocateInstance(FakeByteExtraIntent.class);
    intent.key = key;
    intent.value = value;
    return intent;
  }

  private static final class FakeByteExtraIntent extends android.content.Intent {
    String key;
    byte[] value;

    @Override
    public byte[] getByteArrayExtra(String name) {
      return key != null && key.equals(name) ? value : null;
    }
  }

  @Test
  public void homeControlCommandsManageDevicesAndThreadState() throws Exception {
    assertFalse(GmsHome.isHomeControlPayload(new JSONObject()));
    assertTrue(GmsHome.isHomeControlPayload(new JSONObject().put("action", "state")));

    JSONObject added =
        home.command(
            new JSONObject()
                .put("action", "addDevice")
                .put("deviceId", "lamp-1")
                .put("deviceName", "Desk Lamp")
                .put("vendorId", 0xFFF1)
                .put("productId", 0x8001)
                .put("roomName", "Office")
                .put("onOff", true));
    assertEquals(1, added.getInt("deviceCount"));
    assertEquals("Desk Lamp", added.getJSONArray("devices").getJSONObject(0).getString("deviceName"));
    assertTrue(added.getJSONArray("devices").getJSONObject(0).getBoolean("onOff"));

    JSONObject threadSet =
        home.command(
            new JSONObject()
                .put("action", "setThreadCredentials")
                .put("borderAgentId", "aabbccddeeff0011")
                .put("datasetHex", "0e080000000000010000")
                .put("networkName", "LabThread"));
    assertTrue(threadSet.getBoolean("hasPreferredThreadCredentials"));
    assertEquals("0e080000000000010000", threadSet.getString("preferredThreadDatasetHex"));

    ThreadNetworkClient threadClient = (ThreadNetworkClient) home.createThreadNetworkClient(loader);
    ThreadNetworkCredentials matching =
        new ThreadNetworkCredentials(
            GmsHome.parseDataset("0e080000000000010000"), "LabThread");
    Task<Integer> matchTask = threadClient.isPreferredCredentials(matching);
    drain();
    assertEquals(Integer.valueOf(GmsHome.PREFERRED_CREDENTIALS_MATCHED), matchTask.getResult());

    JSONObject threadCleared =
        home.command(new JSONObject().put("action", "clearThreadCredentials"));
    assertFalse(threadCleared.getBoolean("hasPreferredThreadCredentials"));
    assertEquals(0, threadCleared.getJSONArray("threadCredentials").length());

    JSONObject removed =
        home.command(new JSONObject().put("action", "removeDevice").put("deviceId", "lamp-1"));
    assertEquals(0, removed.getInt("deviceCount"));

    home.command(new JSONObject().put("action", "addDevice").put("deviceName", "Plug"));
    home.command(new JSONObject().put("commissionOutcome", "error"));
    JSONObject state = home.command(new JSONObject().put("action", "state"));
    assertEquals(1, state.getInt("deviceCount"));
    assertEquals("error", state.getString("commissionOutcome"));

    JSONObject cleared = home.command(new JSONObject().put("action", "clear"));
    assertEquals(0, cleared.getInt("deviceCount"));
    assertEquals("ok", cleared.getString("commissionOutcome"));
  }

  @Test
  public void unavailablePlayServicesFailsMatterAndThreadTasks() throws Exception {
    PlayServices.set(PlayServices.State.NONE);

    CommissioningClient matterClient = (CommissioningClient) home.createCommissioningClient(loader);
    Task<IntentSender> commTask =
        matterClient.commissionDevice(new CommissioningRequest("Bulb", new DeviceInfo(1, 2)));
    Task<IntentSender> shareTask = matterClient.shareDevice(new ShareDeviceRequest("Bulb"));

    ThreadNetworkClient threadClient = (ThreadNetworkClient) home.createThreadNetworkClient(loader);
    ThreadBorderAgent agent = new ThreadBorderAgent(new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
    ThreadNetworkCredentials creds =
        new ThreadNetworkCredentials(new byte[] {0x0e, 0x01}, "TestNet");
    Task<IntentSenderResult> prefTask = threadClient.getPreferredCredentials();
    Task<Void> addTask = threadClient.addCredentials(agent, creds);
    Task<Void> removeTask = threadClient.removeCredentials(agent);
    Task<Integer> isPrefTask = threadClient.isPreferredCredentials(creds);

    drain();

    assertFalse(commTask.isSuccessful());
    assertTrue(commTask.getException() instanceof ApiException);
    assertFalse(shareTask.isSuccessful());
    assertTrue(shareTask.getException() instanceof ApiException);
    assertFalse(prefTask.isSuccessful());
    assertTrue(prefTask.getException() instanceof ApiException);
    assertFalse(addTask.isSuccessful());
    assertTrue(addTask.getException() instanceof ApiException);
    assertFalse(removeTask.isSuccessful());
    assertTrue(removeTask.getException() instanceof ApiException);
    assertFalse(isPrefTask.isSuccessful());
    assertTrue(isPrefTask.getException() instanceof ApiException);

    try {
      home.fromIntentSenderResult(loader, Activity.RESULT_OK, null);
      fail("Expected ApiException when Play Services unavailable");
    } catch (ApiException expected) {
      assertEquals(PlayServices.SERVICE_MISSING, expected.getStatusCode());
    }
  }
}
