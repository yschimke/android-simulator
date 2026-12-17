package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.auth.blockstore.BlockstoreClient;
import com.google.android.gms.auth.blockstore.DeleteBytesRequest;
import com.google.android.gms.auth.blockstore.RetrieveBytesRequest;
import com.google.android.gms.auth.blockstore.RetrieveBytesResponse;
import com.google.android.gms.auth.blockstore.StoreBytesData;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.tasks.Task;
import ee.schimke.composeai.simulator.PlayServices;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class BlockStoreSimTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private BlockStoreSim sim;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    sim = BlockStoreSim.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    BlockStoreSim.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void storeRetrieveDeleteAndPackageIsolation() throws Exception {
    BlockstoreClient appA = (BlockstoreClient) sim.createClient(loader, "com.example.a");
    BlockstoreClient appB = (BlockstoreClient) sim.createClient(loader, "com.example.b");
    assertNotNull(appA);
    assertTrue(PlayServices.isSimulatedApi(appA));

    // Default key store + deprecated retrieveBytes()
    byte[] defaultPayload = "default-token".getBytes(StandardCharsets.UTF_8);
    Task<Integer> storeDefault =
        appA.storeBytes(
            new StoreBytesData(defaultPayload, BlockstoreClient.DEFAULT_BYTES_DATA_KEY, true));
    drain();
    assertTrue(storeDefault.isSuccessful());
    assertEquals(Integer.valueOf(defaultPayload.length), storeDefault.getResult());

    Task<byte[]> retrieveDefault = appA.retrieveBytes();
    drain();
    assertTrue(retrieveDefault.isSuccessful());
    assertArrayEquals(defaultPayload, retrieveDefault.getResult());

    // Package B does not see package A's bytes
    Task<byte[]> retrieveB = appB.retrieveBytes();
    drain();
    assertTrue(retrieveB.isSuccessful());
    assertEquals(0, retrieveB.getResult().length);

    // Named keys + RetrieveBytesRequest (specific keys & retrieveAll)
    byte[] authBytes = "session-xyz".getBytes(StandardCharsets.UTF_8);
    Task<Integer> storeNamed = appA.storeBytes(new StoreBytesData(authBytes, "auth_token", false));
    drain();
    assertEquals(Integer.valueOf(authBytes.length), storeNamed.getResult());

    Task<RetrieveBytesResponse> specific =
        appA.retrieveBytes(new RetrieveBytesRequest(Collections.singletonList("auth_token"), false));
    drain();
    assertTrue(specific.isSuccessful());
    assertEquals(1, specific.getResult().getBlockstoreDataMap().size());
    assertArrayEquals(
        authBytes, specific.getResult().getBlockstoreDataMap().get("auth_token").getBytes());

    Task<RetrieveBytesResponse> all =
        appA.retrieveBytes(new RetrieveBytesRequest(Collections.emptyList(), true));
    drain();
    assertTrue(all.isSuccessful());
    assertEquals(2, all.getResult().getBlockstoreDataMap().size());

    // Delete specific key
    Task<Boolean> delOne =
        appA.deleteBytes(new DeleteBytesRequest(Arrays.asList("auth_token"), false));
    drain();
    assertEquals(Boolean.TRUE, delOne.getResult());

    Task<Boolean> delMissing =
        appA.deleteBytes(new DeleteBytesRequest(Arrays.asList("auth_token"), false));
    drain();
    assertEquals(Boolean.FALSE, delMissing.getResult());

    // Delete all remaining keys
    Task<Boolean> delAll = appA.deleteBytes(new DeleteBytesRequest(Collections.emptyList(), true));
    drain();
    assertEquals(Boolean.TRUE, delAll.getResult());

    Task<byte[]> afterDelete = appA.retrieveBytes();
    drain();
    assertEquals(0, afterDelete.getResult().length);
  }

  @Test
  public void commandControlsPutDeleteE2eeClearStateAndPlayServicesErrors() throws Exception {
    BlockstoreClient client = (BlockstoreClient) sim.createClient(loader, "com.example.cmd");

    Task<Boolean> e2ee1 = client.isEndToEndEncryptionAvailable();
    drain();
    assertEquals(Boolean.TRUE, e2ee1.getResult());

    sim.command(new JSONObject().put("action", "e2ee").put("available", false));
    Task<Boolean> e2ee2 = client.isEndToEndEncryptionAvailable();
    drain();
    assertEquals(Boolean.FALSE, e2ee2.getResult());

    sim.command(
        new JSONObject()
            .put("action", "put")
            .put("package", "com.example.cmd")
            .put("key", "k1")
            .put("value", "hello"));
    JSONObject state = sim.command(new JSONObject().put("action", "state"));
    assertEquals(1, state.getInt("entryCount"));
    assertFalse(state.getBoolean("e2eeAvailable"));

    Task<RetrieveBytesResponse> resp =
        client.retrieveBytes(new RetrieveBytesRequest(Collections.singletonList("k1"), false));
    drain();
    assertArrayEquals(
        "hello".getBytes(StandardCharsets.UTF_8),
        resp.getResult().getBlockstoreDataMap().get("k1").getBytes());

    sim.command(
        new JSONObject().put("action", "delete").put("package", "com.example.cmd").put("key", "k1"));
    assertEquals(0, sim.command(new JSONObject().put("action", "state")).getInt("entryCount"));

    sim.command(new JSONObject().put("action", "clear"));
    assertTrue(sim.isEndToEndEncryptionAvailable());

    // Play Services unavailable fails Block Store tasks with ApiException.
    PlayServices.set(PlayServices.State.NONE);
    Task<Boolean> failed = client.isEndToEndEncryptionAvailable();
    drain();
    assertFalse(failed.isSuccessful());
    assertTrue(failed.getException() instanceof ApiException);
  }

  /** A watch has no Block Store: Play services on Wear OS 6 fails every call with 17. */
  @Test
  public void aWatchHasNoBlockStore() throws Exception {
    String before = System.getProperty("composeai.simulator.formFactor");
    System.setProperty("composeai.simulator.formFactor", "wear");
    try {
      BlockstoreClient client = (BlockstoreClient) sim.createClient(loader, "com.example.watch");
      Task<Boolean> e2ee = client.isEndToEndEncryptionAvailable();
      Task<Integer> store =
          client.storeBytes(new StoreBytesData("x".getBytes(), "k", false));
      drain();
      for (Task<?> task : new Task<?>[] {e2ee, store}) {
        ApiException error = (ApiException) task.getException();
        assertEquals(17, error.getStatusCode());
        assertEquals(
            "17: API: Blockstore.API is not available on this device. Connection failed with:"
                + " ConnectionResult{statusCode=API_UNAVAILABLE, resolution=null, message=null}",
            error.getMessage());
      }
    } finally {
      if (before == null) System.clearProperty("composeai.simulator.formFactor");
      else System.setProperty("composeai.simulator.formFactor", before);
    }
  }

  /** Block Store's limits, as Play services 26.48.32 refuses on an emulator. */
  @Test
  public void anEntryHoldsItsKeyAndBytesWithinFourKilobytesAndAnAppSixteenEntries() {
    assertNull(sim.refusal("com.example", "k", new byte[4095]));
    assertEquals(
        "MAX_SIZE_EXCEEDED. Max size allowed: 4096",
        sim.refusal("com.example", "kkkk", new byte[4093]));
    assertNull(sim.refusal("com.example", "kkkk", new byte[4092]));
    assertNull(
        "The default key's name doesn't count",
        sim.refusal("com.example", BlockStoreSim.DEFAULT_BYTES_DATA_KEY, new byte[4096]));
    for (int i = 0; i < 16; i++) sim.putBytes("com.example", "n" + i, new byte[] {1});
    assertEquals(
        "TOO_MANY_ENTRIES. Max entries allowed: 16",
        sim.refusal("com.example", "another", new byte[] {1}));
    assertNull("Replacing one is fine", sim.refusal("com.example", "n3", new byte[] {2}));
    assertNull("Empty bytes delete, never refused", sim.refusal("com.example", "another", new byte[0]));
  }
}
