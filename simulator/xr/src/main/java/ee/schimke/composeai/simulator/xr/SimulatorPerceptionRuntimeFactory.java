package ee.schimke.composeai.simulator.xr;

import android.content.Context;
import androidx.xr.runtime.interfaces.Feature;
import androidx.xr.runtime.internal.JxrRuntime;
import androidx.xr.runtime.internal.PerceptionRuntimeFactory;
import java.util.Set;
import kotlinx.coroutines.CoroutineScope;

/**
 * {@link java.util.ServiceLoader} provider for Jetpack XR's {@link PerceptionRuntimeFactory}.
 *
 * <p>Active only when {@link XrCore#isEnabled()} is {@code true} ({@code --form-factor xr}).
 */
public final class SimulatorPerceptionRuntimeFactory implements PerceptionRuntimeFactory {

  @Override
  public Set<Feature> getRequirements() {
    return SimulatorSceneRuntimeFactory.requirementsForCurrentSession();
  }

  @Override
  public JxrRuntime createRuntime(Context context, CoroutineScope coroutineScope) {
    XrCore core = XrCore.current();
    if (core == null) {
      throw new IllegalStateException("Android XR simulator runtime is not active");
    }
    return XrRuntimeProxies.createPerceptionRuntime(
        core, PerceptionRuntimeFactory.class.getClassLoader());
  }
}
