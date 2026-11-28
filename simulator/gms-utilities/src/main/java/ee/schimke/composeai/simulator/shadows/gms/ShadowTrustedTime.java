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

  @Implementation
  protected static @ClassName(TASK) Object createClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowTrustedTime.class.getClassLoader();
    return TrustedTimeSim.getOrCreate().createClient(loader);
  }
}
