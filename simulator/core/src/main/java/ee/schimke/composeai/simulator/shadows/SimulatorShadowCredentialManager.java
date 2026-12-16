package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.Credentials;
import android.content.Context;
import android.credentials.ClearCredentialStateException;
import android.credentials.ClearCredentialStateRequest;
import android.credentials.CreateCredentialException;
import android.credentials.CreateCredentialRequest;
import android.credentials.CreateCredentialResponse;
import android.credentials.CredentialManager;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.credentials.PrepareGetCredentialResponse;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import java.util.concurrent.Executor;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * The platform {@code CredentialManager}'s requests, answered by {@link Credentials} in place of
 * the system's account sheet, which Robolectric's has no service for. Added to the shadow map by
 * {@link SimulatorSandbox}.
 */
@Implements(value = CredentialManager.class, minSdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
public class SimulatorShadowCredentialManager {

  @Implementation
  protected void getCredential(
      Context context,
      GetCredentialRequest request,
      CancellationSignal cancellationSignal,
      Executor executor,
      OutcomeReceiver<GetCredentialResponse, GetCredentialException> callback) {
    Credentials.get(request, cancellationSignal, executor, callback);
  }

  @Implementation
  protected void createCredential(
      Context context,
      CreateCredentialRequest request,
      CancellationSignal cancellationSignal,
      Executor executor,
      OutcomeReceiver<CreateCredentialResponse, CreateCredentialException> callback) {
    Credentials.create(request, cancellationSignal, executor, callback);
  }

  /**
   * {@code prepareGetCredential}: the response an app without {@code
   * CREDENTIAL_MANAGER_QUERY_CANDIDATE_CREDENTIALS} (a privileged permission) gets on a device, its
   * queries refused, and a pending handle that {@link #getCredential(Context,
   * PrepareGetCredentialResponse.PendingGetCredentialHandle, CancellationSignal, Executor,
   * OutcomeReceiver)} shows as the prepared request.
   */
  @Implementation
  protected void prepareGetCredential(
      GetCredentialRequest request,
      CancellationSignal cancellationSignal,
      Executor executor,
      OutcomeReceiver<PrepareGetCredentialResponse, GetCredentialException> callback) {
    Credentials.prepare(request, cancellationSignal, executor, callback);
  }

  @Implementation
  protected void getCredential(
      Context context,
      PrepareGetCredentialResponse.PendingGetCredentialHandle handle,
      CancellationSignal cancellationSignal,
      Executor executor,
      OutcomeReceiver<GetCredentialResponse, GetCredentialException> callback) {
    Credentials.getPrepared(handle, cancellationSignal, executor, callback);
  }

  @Implementation
  protected void clearCredentialState(
      ClearCredentialStateRequest request,
      CancellationSignal cancellationSignal,
      Executor executor,
      OutcomeReceiver<Void, ClearCredentialStateException> callback) {
    Credentials.clear(request, cancellationSignal, executor, callback);
  }
}
