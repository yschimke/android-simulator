package ee.schimke.composeai.simulator.xr;

import android.app.Activity;
import androidx.xr.runtime.interfaces.Feature;
import androidx.xr.runtime.internal.JxrRuntime;
import androidx.xr.runtime.internal.RenderingRuntimeFactory;
import java.util.List;
import java.util.Set;

/**
 * {@link java.util.ServiceLoader} provider for Jetpack XR's {@link RenderingRuntimeFactory}.
 *
 * <p>Active only when {@link XrCore#isEnabled()} is {@code true} ({@code --form-factor xr}).
 */
public final class SimulatorRenderingRuntimeFactory implements RenderingRuntimeFactory {

  @Override
  public Set<Feature> getRequirements() {
    return SimulatorSceneRuntimeFactory.requirementsForCurrentSession();
  }

  @Override
  public JxrRuntime create(List<? extends JxrRuntime> runtimes, Activity activity) {
    if (!XrCore.isEnabled()) {
      throw new IllegalStateException("Android XR simulator runtime is not active");
    }
    return XrRuntimeProxies.createRenderingRuntime(RenderingRuntimeFactory.class.getClassLoader());
  }
}
