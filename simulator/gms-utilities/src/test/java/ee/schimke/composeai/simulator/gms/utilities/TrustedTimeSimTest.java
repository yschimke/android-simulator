package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.time.TrustedTimeClient;
import ee.schimke.composeai.simulator.PlayServices;
import ee.schimke.composeai.simulator.SimulatorClock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class TrustedTimeSimTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    TrustedTimeSim.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void createClientReadsSimulatedClockAndHandlesDispose() throws Exception {
    AtomicLong fakeClock = new AtomicLong(1_735_689_600_000L);
    TrustedTimeSim sim = TrustedTimeSim.installForTest(queue::add, fakeClock::get);

    @SuppressWarnings("unchecked")
    Task<TrustedTimeClient> task = (Task<TrustedTimeClient>) sim.createClient(loader);
    assertFalse(task.isComplete());
    drain();
    assertTrue(task.isSuccessful());

    TrustedTimeClient client = task.getResult();
    assertNotNull(client);
    assertTrue(PlayServices.isSimulatedApi(client));
    assertEquals(Long.valueOf(1_735_689_600_000L), client.computeCurrentUnixEpochMillis());
    assertEquals(Instant.ofEpochMilli(1_735_689_600_000L), client.computeCurrentInstant());

    // Advance simulated clock and verify client reflects new time immediately.
    fakeClock.addAndGet(60_000L);
    assertEquals(Long.valueOf(1_735_689_660_000L), client.computeCurrentUnixEpochMillis());
    assertEquals(Instant.ofEpochMilli(1_735_689_660_000L), client.computeCurrentInstant());

    // Dispose completes task and stops returning timestamps.
    Task<Void> disposed = client.dispose();
    drain();
    assertTrue(disposed.isSuccessful());
    assertNull(client.computeCurrentUnixEpochMillis());
    assertNull(client.computeCurrentInstant());
  }

  @Test
  public void defaultClockReadsSimulatorClockAndFailsWhenPlayServicesUnavailable() {
    TrustedTimeSim sim = TrustedTimeSim.installForTest(queue::add, null);

    @SuppressWarnings("unchecked")
    Task<TrustedTimeClient> task = (Task<TrustedTimeClient>) sim.createClient(loader);
    drain();
    assertTrue(task.isSuccessful());
    long before = SimulatorClock.nowMillis();
    Long trusted = task.getResult().computeCurrentUnixEpochMillis();
    long after = SimulatorClock.nowMillis();
    assertNotNull(trusted);
    assertTrue(trusted >= before && trusted <= after);

    PlayServices.set(PlayServices.State.NONE);
    Task<?> failed = (Task<?>) sim.createClient(loader);
    drain();
    assertFalse(failed.isSuccessful());
    assertTrue(failed.getException() instanceof ApiException);
  }
}
