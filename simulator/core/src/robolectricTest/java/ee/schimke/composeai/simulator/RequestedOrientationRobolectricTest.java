package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowActivity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/**
 * What an activity asked for with {@code setRequestedOrientation} outlives a relaunch, as the
 * activity record keeps it on a device; until it asks, the request is the manifest's.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowActivity.class)
public class RequestedOrientationRobolectricTest {

  @Test
  public void aRuntimeRequestIsCarriedToTheRelaunchedActivity() {
    Activity old = Robolectric.buildActivity(Activity.class).setup().get();
    old.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
    Activity fresh = Robolectric.buildActivity(Activity.class).get();

    SimulatorShadowActivity.carryRequestedOrientation(old, fresh);

    assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, fresh.getRequestedOrientation());
    // A later request of its own wins.
    fresh.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, fresh.getRequestedOrientation());
  }

  @Test
  public void withoutARequestTheRelaunchedActivityKeepsTheManifests() {
    Activity old = Robolectric.buildActivity(Activity.class).setup().get();
    Activity fresh = Robolectric.buildActivity(Activity.class).get();
    int manifest = fresh.getRequestedOrientation();

    SimulatorShadowActivity.carryRequestedOrientation(old, fresh);

    assertEquals(manifest, fresh.getRequestedOrientation());
  }
}
