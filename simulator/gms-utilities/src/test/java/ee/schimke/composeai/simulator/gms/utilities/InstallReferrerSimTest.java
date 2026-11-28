package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.android.installreferrer.api.InstallReferrerClient;
import com.android.installreferrer.api.InstallReferrerStateListener;
import com.android.installreferrer.api.ReferrerDetails;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class InstallReferrerSimTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private InstallReferrerSim sim;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    sim = InstallReferrerSim.installForTest(queue::add);
  }

  @After
  public void tearDown() {
    InstallReferrerSim.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void connectionLifecycleAndReferrerCommand() throws Exception {
    InstallReferrerClient client = (InstallReferrerClient) sim.createClient(null);
    assertFalse(client.isReady());

    sim.command(
        new JSONObject()
            .put("referrer", "utm_source=campaign&utm_medium=cpc")
            .put("clickTimestampSeconds", 1700000100L)
            .put("installBeginTimestampSeconds", 1700000200L)
            .put("instantParam", true));

    AtomicInteger setupCode = new AtomicInteger(-99);
    client.startConnection(
        new InstallReferrerStateListener() {
          @Override
          public void onInstallReferrerSetupFinished(int responseCode) {
            setupCode.set(responseCode);
          }

          @Override
          public void onInstallReferrerServiceDisconnected() {}
        });

    assertTrue(client.isReady());
    assertEquals(-99, setupCode.get());
    drain();
    assertEquals(InstallReferrerSim.RESPONSE_OK, setupCode.get());

    ReferrerDetails details = client.getInstallReferrer();
    assertNotNull(details);
    assertEquals("utm_source=campaign&utm_medium=cpc", details.getInstallReferrer());
    assertEquals(1700000100L, details.getReferrerClickTimestampSeconds());
    assertEquals(1700000200L, details.getInstallBeginTimestampSeconds());
    assertTrue(details.getGooglePlayInstantParam());

    client.endConnection();
    assertFalse(client.isReady());
    try {
      client.getInstallReferrer();
      fail("Expected IllegalStateException after endConnection()");
    } catch (IllegalStateException expected) {
    }
  }

  @Test
  public void responseCodeClearAndPlayServicesUnavailable() throws Exception {
    sim.command(new JSONObject().put("responseCode", "feature_not_supported"));
    InstallReferrerClient client = (InstallReferrerClient) sim.createClient(null);
    AtomicInteger code = new AtomicInteger(-99);
    client.startConnection(
        new InstallReferrerStateListener() {
          @Override
          public void onInstallReferrerSetupFinished(int responseCode) {
            code.set(responseCode);
          }

          @Override
          public void onInstallReferrerServiceDisconnected() {}
        });
    drain();
    assertEquals(InstallReferrerSim.RESPONSE_FEATURE_NOT_SUPPORTED, code.get());
    assertFalse(client.isReady());

    // Clear resets back to defaults.
    JSONObject cleared = sim.command(new JSONObject().put("action", "clear"));
    assertEquals(InstallReferrerSim.DEFAULT_REFERRER, cleared.getString("referrer"));
    assertEquals(0L, cleared.getLong("clickTimestampSeconds"));
    assertEquals(0L, cleared.getLong("installBeginTimestampSeconds"));
    assertFalse(cleared.getBoolean("instantParam"));
    assertEquals(InstallReferrerSim.RESPONSE_OK, cleared.getInt("responseCode"));

    // Play Services unavailable overrides response to SERVICE_UNAVAILABLE.
    PlayServices.set(PlayServices.State.NONE);
    client.startConnection(
        new InstallReferrerStateListener() {
          @Override
          public void onInstallReferrerSetupFinished(int responseCode) {
            code.set(responseCode);
          }

          @Override
          public void onInstallReferrerServiceDisconnected() {}
        });
    drain();
    assertEquals(InstallReferrerSim.RESPONSE_SERVICE_UNAVAILABLE, code.get());
    assertFalse(client.isReady());
  }

  @Test
  public void createClientReturnsNullWhenSdkAbsent() {
    ClassLoader withoutSdk =
        new ClassLoader(getClass().getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("com.android.installreferrer.")) {
              throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
          }
        };
    assertNull(sim.createClient(null, withoutSdk));
  }
}
