package ee.schimke.composeai.simulator.xr;

import android.app.Activity;
import androidx.xr.runtime.interfaces.Feature;
import androidx.xr.runtime.internal.JxrRuntime;
import androidx.xr.runtime.internal.SceneRuntimeFactory;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * {@link java.util.ServiceLoader} provider for Jetpack XR's {@link SceneRuntimeFactory}.
 *
 * <p>Selected automatically on {@code --form-factor xr} launches (where {@link XrCore#isEnabled()}
 * is {@code true} and {@code getRequirements()} is empty, matching Robolectric's empty feature set)
 * and skipped on every other form factor.
 */
public final class SimulatorSceneRuntimeFactory implements SceneRuntimeFactory {

  @Override
  public Set<Feature> getRequirements() {
    return requirementsForCurrentSession();
  }

  @Override
  public JxrRuntime create(Activity activity) {
    return create(activity, false);
  }

  @Override
  public JxrRuntime create(Activity activity, boolean unscaledGravityAlignedActivitySpace) {
    XrCore core = XrCore.current();
    if (core == null) {
      throw new IllegalStateException("Android XR simulator runtime is not active");
    }
    return XrRuntimeProxies.createSceneRuntime(
        core, activity, SceneRuntimeFactory.class.getClassLoader());
  }

  static Set<Feature> requirementsForCurrentSession() {
    if (XrCore.isEnabled()) {
      return Collections.emptySet();
    }
    Set<Feature> impossible = new LinkedHashSet<>();
    impossible.add(Feature.FULLSTACK);
    impossible.add(Feature.OPEN_XR);
    impossible.add(Feature.SPATIAL);
    impossible.add(Feature.PROJECTED);
    return Collections.unmodifiableSet(impossible);
  }
}
