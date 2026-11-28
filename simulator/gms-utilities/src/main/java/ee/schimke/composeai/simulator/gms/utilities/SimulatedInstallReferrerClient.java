package ee.schimke.composeai.simulator.gms.utilities;

import android.content.Context;
import android.os.Bundle;
import android.os.RemoteException;
import com.android.installreferrer.api.InstallReferrerClient;
import com.android.installreferrer.api.InstallReferrerStateListener;
import com.android.installreferrer.api.ReferrerDetails;
import java.lang.reflect.Constructor;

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
    return buildReferrerDetails();
  }

  private ReferrerDetails buildReferrerDetails() {
    String referrer = sim.referrer();
    long clickTimestampSeconds = sim.clickTimestampSeconds();
    long installBeginTimestampSeconds = sim.installBeginTimestampSeconds();
    boolean instantParam = sim.instantParam();
    try {
      Bundle bundle = new Bundle();
      bundle.putString("install_referrer", referrer);
      bundle.putLong("referrer_click_timestamp_seconds", clickTimestampSeconds);
      bundle.putLong("install_begin_timestamp_seconds", installBeginTimestampSeconds);
      bundle.putLong("referrer_click_timestamp_server_seconds", clickTimestampSeconds);
      bundle.putLong("install_begin_timestamp_server_seconds", installBeginTimestampSeconds);
      bundle.putBoolean("google_play_instant", instantParam);
      return new ReferrerDetails(bundle);
    } catch (RuntimeException stubbedAndroidJar) {
      // Plain JVM unit tests run against android.jar where Bundle throws "Stub!".
      try {
        Constructor<ReferrerDetails> testCtor =
            ReferrerDetails.class.getDeclaredConstructor(
                String.class, long.class, long.class, boolean.class);
        testCtor.setAccessible(true);
        return testCtor.newInstance(
            referrer, clickTimestampSeconds, installBeginTimestampSeconds, instantParam);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("Failed to construct ReferrerDetails", e);
      }
    }
  }
}
