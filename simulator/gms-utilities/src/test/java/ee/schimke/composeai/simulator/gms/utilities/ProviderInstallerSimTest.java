package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Intent;
import com.google.android.gms.common.GooglePlayServicesNotAvailableException;
import com.google.android.gms.security.ProviderInstaller;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ProviderInstallerSimTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private ProviderInstallerSim sim;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    sim = ProviderInstallerSim.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    ProviderInstallerSim.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void installIfNeededSucceedsWhenInstalledAndThrowsWhenUnavailable() {
    // Succeeds as a no-op when Play Services is installed.
    sim.installIfNeeded(loader);

    PlayServices.set(PlayServices.State.NONE);
    try {
      sim.installIfNeeded(loader);
      fail("Expected GooglePlayServicesNotAvailableException");
    } catch (Throwable t) {
      assertTrue(
          "Expected GooglePlayServicesNotAvailableException, got " + t,
          t instanceof GooglePlayServicesNotAvailableException);
      assertEquals(
          PlayServices.SERVICE_MISSING,
          ((GooglePlayServicesNotAvailableException) t).errorCode);
    }
  }

  @Test
  public void installIfNeededAsyncDispatchesSuccessAndFailureOnMainExecutor() {
    AtomicBoolean installed = new AtomicBoolean(false);
    AtomicInteger failedCode = new AtomicInteger(-1);
    AtomicReference<Intent> failedIntent = new AtomicReference<>(null);

    ProviderInstaller.ProviderInstallListener listener =
        new ProviderInstaller.ProviderInstallListener() {
          @Override
          public void onProviderInstalled() {
            installed.set(true);
          }

          @Override
          public void onProviderInstallFailed(int errorCode, Intent recoveryIntent) {
            failedCode.set(errorCode);
            failedIntent.set(recoveryIntent);
          }
        };

    sim.installIfNeededAsync(loader, listener);
    assertFalse(installed.get());
    drain();
    assertTrue(installed.get());
    assertEquals(-1, failedCode.get());

    installed.set(false);
    PlayServices.set(PlayServices.State.DISABLED);
    sim.installIfNeededAsync(loader, listener);
    assertEquals(-1, failedCode.get());
    drain();
    assertFalse(installed.get());
    assertEquals(PlayServices.status(0), failedCode.get());
    assertNull(failedIntent.get());
  }
}
