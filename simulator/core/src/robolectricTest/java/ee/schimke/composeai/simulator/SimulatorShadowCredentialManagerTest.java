package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.credentials.ClearCredentialStateException;
import android.credentials.ClearCredentialStateRequest;
import android.credentials.CredentialManager;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCredentialManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = SimulatorShadowCredentialManager.class)
public class SimulatorShadowCredentialManagerTest {

  private final List<JSONObject> events = new ArrayList<>();

  @Before
  public void setUp() {
    Protocol protocol = Protocol.create();
    protocol.addListener(events::add);
    Credentials.protocol = protocol;
  }

  @After
  public void tearDown() {
    Credentials.protocol = null;
  }

  @Test
  public void clearCredentialStateInvokesCallbackAndEmitsEvent() {
    Application app = RuntimeEnvironment.getApplication();
    CredentialManager cm = app.getSystemService(CredentialManager.class);
    AtomicBoolean completed = new AtomicBoolean(false);
    AtomicReference<ClearCredentialStateException> error = new AtomicReference<>();

    cm.clearCredentialState(
        new ClearCredentialStateRequest(new Bundle()),
        new CancellationSignal(),
        Runnable::run,
        new OutcomeReceiver<>() {
          @Override
          public void onResult(Void result) {
            completed.set(true);
          }

          @Override
          public void onError(ClearCredentialStateException e) {
            error.set(e);
          }
        });

    assertTrue("clearCredentialState should invoke onResult", completed.get());
    assertEquals(null, error.get());
    assertEquals(1, events.size());
    assertEquals("credentials", events.get(0).optString("event"));
    assertEquals("clear", events.get(0).optString("op"));
    assertEquals("cleared", events.get(0).optString("state"));
  }

  @Test
  public void clearCredentialStateSkipsWhenAlreadyCancelled() {
    Application app = RuntimeEnvironment.getApplication();
    CredentialManager cm = app.getSystemService(CredentialManager.class);
    CancellationSignal signal = new CancellationSignal();
    signal.cancel();
    AtomicBoolean completed = new AtomicBoolean(false);

    cm.clearCredentialState(
        new ClearCredentialStateRequest(new Bundle()),
        signal,
        Runnable::run,
        new OutcomeReceiver<>() {
          @Override
          public void onResult(Void result) {
            completed.set(true);
          }

          @Override
          public void onError(ClearCredentialStateException e) {
            completed.set(true);
          }
        });

    assertFalse(completed.get());
    assertTrue(events.isEmpty());
  }
}
