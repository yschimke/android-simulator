package ee.schimke.composeai.simulator.shadows.gms;

import android.app.Activity;
import android.content.Context;
import ee.schimke.composeai.simulator.gms.home.GmsHome;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.home.matter.Matter} returning a simulated {@code
 * CommissioningClient} backed by {@link GmsHome}.
 */
@Implements(className = ShadowMatter.MATTER, isInAndroidSdk = false)
public class ShadowMatter {

  public static final String MATTER = "com.google.android.gms.home.matter.Matter";
  private static final String COMMISSIONING_CLIENT =
      "com.google.android.gms.home.matter.commissioning.CommissioningClient";

  @Implementation
  protected static @ClassName(COMMISSIONING_CLIENT) Object getCommissioningClient(
      Activity activity) {
    ClassLoader loader =
        activity != null ? activity.getClassLoader() : ShadowMatter.class.getClassLoader();
    return GmsHome.getOrCreate().createCommissioningClient(loader);
  }

  @Implementation
  protected static @ClassName(COMMISSIONING_CLIENT) Object getCommissioningClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowMatter.class.getClassLoader();
    return GmsHome.getOrCreate().createCommissioningClient(loader);
  }
}
