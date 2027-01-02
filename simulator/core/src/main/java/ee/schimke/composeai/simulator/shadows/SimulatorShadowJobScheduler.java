package ee.schimke.composeai.simulator.shadows;

import android.Manifest;
import android.app.Application;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.pm.PackageManager;
import android.os.Build;
import ee.schimke.composeai.simulator.Permissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowJobScheduler;

/**
 * Robolectric's {@code JobSchedulerImpl} shadow, with every instance known: an app
 * gets a scheduler for each namespace it uses ({@code JobScheduler.forNamespace}), which lists only
 * that namespace's jobs, and {@link Jobs} goes through all of them. Also enforces Android 14 (API 34+)
 * {@code ACCESS_NETWORK_STATE} checks when scheduling jobs with network constraints. Added to the
 * shadow map by {@link SimulatorSandbox}.
 */
@Implements(className = "android.app.JobSchedulerImpl", isInAndroidSdk = false)
public class SimulatorShadowJobScheduler extends ShadowJobScheduler.ShadowJobSchedulerImpl {

  private static final Set<SimulatorShadowJobScheduler> instances =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  @RealObject JobScheduler real;

  public SimulatorShadowJobScheduler() {
    instances.add(this);
  }

  public JobScheduler real() {
    return real;
  }

  @Implementation
  @Override
  public int schedule(JobInfo job) {
    validateNetworkPermission(job);
    return super.schedule(job);
  }

  private static void validateNetworkPermission(JobInfo job) {
    if (job == null || Build.VERSION.SDK_INT < 34) return;
    Application app = RuntimeEnvironment.getApplication();
    if (app == null || Permissions.targetSdk(app) < 34) return;
    boolean hasNetworkConstraint =
        job.getNetworkType() != JobInfo.NETWORK_TYPE_NONE || job.getRequiredNetwork() != null;
    if (!hasNetworkConstraint) return;
    if (app.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)
        != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException(
          "JobScheduler: scheduling a job with a network constraint on API 34+ requires"
              + " android.permission.ACCESS_NETWORK_STATE");
    }
  }

  public static List<SimulatorShadowJobScheduler> all() {
    synchronized (instances) {
      return new ArrayList<>(instances);
    }
  }
}
