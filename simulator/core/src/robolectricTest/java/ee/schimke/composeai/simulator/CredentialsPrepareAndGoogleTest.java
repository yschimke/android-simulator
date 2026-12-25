package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import android.app.Application;
import android.credentials.CredentialManager;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.credentials.PrepareGetCredentialResponse;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCredentialManager;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/**
 * {@code prepareGetCredential} and Sign in with Google's refusals, as Play services 26.48.32 gives
 * them on an emulator.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowCredentialManager.class)
public class CredentialsPrepareAndGoogleTest {

  private CredentialManager cm;

  @BeforeEach
  public void setUp() throws Exception {
    Credentials.protocol = Protocol.create();
    Credentials.passkeys = null;
    Credentials.command(new JSONObject().put("policy", "auto").put("forget", true));
    Application app = RuntimeEnvironment.getApplication();
    cm = app.getSystemService(CredentialManager.class);
  }

  @AfterEach
  public void tearDown() throws Exception {
    Credentials.command(new JSONObject().put("policy", "auto").put("forget", true));
    Credentials.googleAccounts = null;
    Credentials.protocol = null;
  }

  private static <T, E extends Throwable> OutcomeReceiver<T, E> into(AtomicReference<T> value, AtomicReference<E> error) {
    return new OutcomeReceiver<>() {
      @Override
      public void onResult(T result) {
        value.set(result);
      }

      @Override
      public void onError(E e) {
        error.set(e);
      }
    };
  }

  private static GetCredentialRequest passwords() {
    return new GetCredentialRequest.Builder(new Bundle())
        .addCredentialOption(
            new CredentialOption.Builder(Credentials.PASSWORD, new Bundle(), new Bundle()).build())
        .build();
  }

  @Test
  public void aPreparedRequestRefusesQueriesAndShowsLater() throws Exception {
    Credentials.command(
        new JSONObject().put("save", new JSONObject().put("id", "probe-user").put("password", "pw")));
    AtomicReference<PrepareGetCredentialResponse> prepared = new AtomicReference<>();
    AtomicReference<GetCredentialException> error = new AtomicReference<>();
    cm.prepareGetCredential(passwords(), new CancellationSignal(), Runnable::run, into(prepared, error));
    assertNull(error.get());
    assertNotNull(prepared.get());
    try {
      prepared.get().hasCredentialResults(Credentials.PASSWORD);
      fail("no query permission");
    } catch (SecurityException expected) {
      assertEquals("caller doesn't have the permission to query credential results", expected.getMessage());
    }

    AtomicReference<GetCredentialResponse> got = new AtomicReference<>();
    AtomicReference<GetCredentialException> failed = new AtomicReference<>();
    cm.getCredential(
        RuntimeEnvironment.getApplication(),
        prepared.get().getPendingGetCredentialHandle(),
        new CancellationSignal(),
        Runnable::run,
        into(got, failed));
    ShadowLooper.idleMainLooper();
    assertNull(failed.get());
    assertEquals(
        "probe-user",
        got.get().getCredential().getData().getString("androidx.credentials.BUNDLE_KEY_ID"));
  }

  private static final class FakeGoogle implements Credentials.GoogleAccounts {
    String refusal;

    @Override
    public Bundle credential(Bundle option) {
      return null;
    }

    @Override
    public String describe(Bundle credential) {
      return "";
    }

    @Override
    public String account() {
      return "simulator@example.com";
    }

    @Override
    public String refusal(Bundle option) {
      return refusal;
    }
  }

  private GetCredentialException googleError(FakeGoogle google) {
    Credentials.googleAccounts = google;
    GetCredentialRequest request =
        new GetCredentialRequest.Builder(new Bundle())
            .addCredentialOption(
                new CredentialOption.Builder(Credentials.GOOGLE_ID, new Bundle(), new Bundle()).build())
            .build();
    AtomicReference<GetCredentialResponse> got = new AtomicReference<>();
    AtomicReference<GetCredentialException> error = new AtomicReference<>();
    cm.getCredential(RuntimeEnvironment.getApplication(), request, new CancellationSignal(), Runnable::run, into(got, error));
    ShadowLooper.idleMainLooper();
    assertNull(got.get());
    return error.get();
  }

  @Test
  public void anUnregisteredClientIsNoCredentialWithPlayServicesWording() {
    FakeGoogle google = new FakeGoogle();
    google.refusal = "unregistered";
    GetCredentialException error = googleError(google);
    assertEquals(GetCredentialException.TYPE_NO_CREDENTIAL, error.getType());
    assertEquals("No credentials available", error.getMessage());
  }

  @Test
  public void signInWithGoogleForAnUnregisteredClientFailsReauth() {
    FakeGoogle google = new FakeGoogle();
    google.refusal = "reauth";
    GetCredentialException error = googleError(google);
    assertEquals(GetCredentialException.TYPE_USER_CANCELED, error.getType());
    assertEquals("[16] Account reauth failed.", error.getMessage());
  }

  @Test
  public void anAskedForGoogleAnswerIsRefusedForAnUnregisteredClient() throws Exception {
    Credentials.command(new JSONObject().put("policy", "ask"));
    FakeGoogle google = new FakeGoogle();
    google.refusal = "reauth";
    Credentials.googleAccounts = google;
    GetCredentialRequest request =
        new GetCredentialRequest.Builder(new Bundle())
            .addCredentialOption(
                new CredentialOption.Builder(Credentials.GOOGLE_ID, new Bundle(), new Bundle()).build())
            .build();
    AtomicReference<GetCredentialResponse> got = new AtomicReference<>();
    AtomicReference<GetCredentialException> error = new AtomicReference<>();
    cm.getCredential(RuntimeEnvironment.getApplication(), request, new CancellationSignal(), Runnable::run, into(got, error));
    ShadowLooper.idleMainLooper();
    assertNull(error.get());

    Credentials.command(new JSONObject().put("answer", "google"));
    ShadowLooper.idleMainLooper();
    assertNull(got.get());
    assertEquals(GetCredentialException.TYPE_USER_CANCELED, error.get().getType());
    assertEquals("[16] Account reauth failed.", error.get().getMessage());
  }
}
