package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.credentials.ClearCredentialStateException;
import android.credentials.ClearCredentialStateRequest;
import android.credentials.CredentialManager;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.os.Looper;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCredentialManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowCredentialManager.class)
public class SimulatorShadowCredentialManagerTest {

  private final List<JSONObject> events = new ArrayList<>();

  @BeforeEach
  public void setUp() {
    Protocol protocol = Protocol.create();
    protocol.addListener(events::add);
    Credentials.protocol = protocol;
  }

  @AfterEach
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

  /**
   * A watch's selector opens with nothing saved, for a password too (Wear OS 6): "Choose a sign
   * in", which dismissed cancels the request.
   */
  @Test
  public void aWatchShowsChooseASignInForAPasswordWithNothingSaved() throws Exception {
    String before = System.getProperty(FormFactor.PROPERTY);
    System.setProperty(FormFactor.PROPERTY, "wear");
    try {
      Application app = RuntimeEnvironment.getApplication();
      CredentialManager cm = app.getSystemService(CredentialManager.class);
      AtomicReference<GetCredentialException> error = new AtomicReference<>();
      GetCredentialRequest request =
          new GetCredentialRequest.Builder(new Bundle())
              .addCredentialOption(
                  new CredentialOption.Builder(
                          Credentials.PASSWORD, new Bundle(), new Bundle())
                      .build())
              .build();
      cm.getCredential(
          app,
          request,
          new CancellationSignal(),
          Runnable::run,
          new OutcomeReceiver<GetCredentialResponse, GetCredentialException>() {
            @Override
            public void onResult(GetCredentialResponse result) {}

            @Override
            public void onError(GetCredentialException e) {
              error.set(e);
            }
          });
      for (int i = 0; i < 100 && error.get() == null; i++) {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        Thread.sleep(20);
      }
      assertEquals(GetCredentialException.TYPE_USER_CANCELED, error.get().getType());
      assertEquals("User cancelled the selector", error.get().getMessage());
      boolean sheet = false;
      for (JSONObject event : events) {
        JSONObject shown = event.optJSONObject("sheet");
        if (shown != null && "chooseSignIn".equals(shown.optString("sheet"))) {
          sheet = "Choose a sign in".equals(shown.optString("title"));
        }
      }
      assertTrue("a chooseSignIn sheet: " + events, sheet);
    } finally {
      if (before == null) System.clearProperty(FormFactor.PROPERTY);
      else System.setProperty(FormFactor.PROPERTY, before);
    }
  }
}
