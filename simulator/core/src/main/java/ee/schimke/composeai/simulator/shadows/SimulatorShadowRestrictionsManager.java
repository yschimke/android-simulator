package ee.schimke.composeai.simulator.shadows;

import android.content.RestrictionsManager;
import android.os.Bundle;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowRestrictionsManager;

/**
 * Robolectric's {@code RestrictionsManager}, but with no restrictions set it reports an empty
 * bundle, as a device with no managed configuration does. Robolectric's reports null, and an app
 * that reads its managed configuration at start (Mattermost's EMM module) fails on it. Restrictions
 * {@link ShadowRestrictionsManager#setApplicationRestrictions} was given are still what it reports.
 */
@Implements(RestrictionsManager.class)
public class SimulatorShadowRestrictionsManager extends ShadowRestrictionsManager {

  @Implementation
  @Override
  protected Bundle getApplicationRestrictions() {
    Bundle restrictions = super.getApplicationRestrictions();
    return restrictions != null ? restrictions : new Bundle();
  }
}
