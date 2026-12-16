package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.utilities.TrustedTimeSim;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.time.TrustedTime} returning a {@code
 * Task<TrustedTimeClient>} backed by {@link TrustedTimeSim} and {@code SimulatorClock}.
 */
@Implements(className = ShadowTrustedTime.TRUSTED_TIME, isInAndroidSdk = false)
public class ShadowTrustedTime {

  public static final String TRUSTED_TIME = "com.google.android.gms.time.TrustedTime";
  private static final String TASK = "com.google.android.gms.tasks.Task";

  /**
   * {@code createClient(Activity)}, the overload an activity's call picks (play-services-time 16):
   * as {@link #createClient(Context)}. Unshadowed, it reached the real client, which found no Play
   * services and failed with {@code API_UNAVAILABLE}.
   */
  @Implementation
  protected static @ClassName(TASK) Object createClient(android.app.Activity activity) {
    return createClient((Context) activity);
  }

  @Implementation
  protected static @ClassName(TASK) Object createClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowTrustedTime.class.getClassLoader();
    return TrustedTimeSim.getOrCreate().createClient(loader);
  }
}
