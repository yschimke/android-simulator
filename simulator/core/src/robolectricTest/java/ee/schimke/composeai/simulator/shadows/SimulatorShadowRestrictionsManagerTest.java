package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.RestrictionsManager;
import android.os.Bundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowRestrictionsManager;

/**
 * With no managed configuration, an app's restrictions are an empty bundle, as on a device; set
 * ones are reported as they were set.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowRestrictionsManager.class})
public class SimulatorShadowRestrictionsManagerTest {

  private static RestrictionsManager restrictions() {
    return (RestrictionsManager)
        RuntimeEnvironment.getApplication().getSystemService(Context.RESTRICTIONS_SERVICE);
  }

  @Test
  public void noManagedConfigurationIsAnEmptyBundle() {
    Bundle bundle = restrictions().getApplicationRestrictions();
    assertNotNull(bundle);
    assertTrue(bundle.isEmpty());
  }

  @Test
  public void setRestrictionsAreReported() {
    Bundle set = new Bundle();
    set.putString("serverUrl", "https://chat.example.com");
    ((ShadowRestrictionsManager) Shadow.extract(restrictions())).setApplicationRestrictions(set);
    assertEquals(
        "https://chat.example.com", restrictions().getApplicationRestrictions().getString("serverUrl"));
  }
}
