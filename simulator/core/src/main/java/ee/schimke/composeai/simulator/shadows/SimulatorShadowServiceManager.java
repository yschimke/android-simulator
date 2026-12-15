package ee.schimke.composeai.simulator.shadows;

import android.os.IBinder;
import ee.schimke.composeai.simulator.ServiceStubs;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowServiceManager;

/**
 * {@code ServiceManager}, telling {@link ServiceStubs} each service it hands out, so that the
 * calls an empty proxy answers are counted ({@code serviceStubs}).
 */
@Implements(className = "android.os.ServiceManager", isInAndroidSdk = false)
public class SimulatorShadowServiceManager extends ShadowServiceManager {

  @Implementation
  protected static IBinder getService(String name) {
    ServiceStubs.watch(name);
    return ShadowServiceManager.getService(name);
  }

  @Implementation
  protected static IBinder checkService(String name) {
    ServiceStubs.watch(name);
    return ShadowServiceManager.checkService(name);
  }

  @Implementation(minSdk = 30)
  protected static IBinder waitForService(String name) throws InterruptedException {
    ServiceStubs.watch(name);
    return ShadowServiceManager.waitForService(name);
  }

  @Implementation(minSdk = 30)
  protected static IBinder waitForDeclaredService(String name) throws InterruptedException {
    ServiceStubs.watch(name);
    return ShadowServiceManager.waitForDeclaredService(name);
  }
}
