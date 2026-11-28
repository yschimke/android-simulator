package ee.schimke.composeai.simulator.gms.utilities;

import android.content.Context;
import android.os.RemoteException;
import com.android.installreferrer.api.InstallReferrerClient;
import com.android.installreferrer.api.InstallReferrerStateListener;
import com.android.installreferrer.api.ReferrerDetails;

/**
 * Concrete {@link InstallReferrerClient} subclass backed by {@link InstallReferrerSim}.
 *
 * <p>Compiled against {@code gmsStubs}; loaded inside the sandbox against the app's own {@code
 * com.android.installreferrer} classes.
 */
public final class SimulatedInstallReferrerClient extends InstallReferrerClient {

  private final InstallReferrerSim sim;
  @SuppressWarnings("unused")
  private final Context context;
  private volatile boolean connected;

  public SimulatedInstallReferrerClient(InstallReferrerSim sim, Context context) {
    this.sim = sim;
    this.context = context;
  }

  @Override
  public boolean isReady() {
    return connected;
  }

  @Override
  public void startConnection(InstallReferrerStateListener listener) {
    int code = sim.effectiveResponseCode();
    connected = (code == InstallReferrerSim.RESPONSE_OK);
    if (listener != null) {
      sim.mainExecutor().execute(() -> listener.onInstallReferrerSetupFinished(code));
    }
  }

  @Override
  public void endConnection() {
    connected = false;
  }

  @Override
  public ReferrerDetails getInstallReferrer() throws RemoteException {
    if (!connected) {
      throw new IllegalStateException(
          "Service not connected. Please start a connection before using the service.");
    }
    return sim.buildReferrerDetails();
  }
}
