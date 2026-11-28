package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Intent;
import ee.schimke.composeai.simulator.gms.home.GmsHome;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.home.matter.commissioning.CommissioningResult} routing
 * {@code fromIntentSenderResult} to {@link GmsHome}.
 */
@Implements(className = ShadowCommissioningResult.COMMISSIONING_RESULT, isInAndroidSdk = false)
public class ShadowCommissioningResult {

  public static final String COMMISSIONING_RESULT =
      "com.google.android.gms.home.matter.commissioning.CommissioningResult";

  @Implementation
  protected static @ClassName(COMMISSIONING_RESULT) Object fromIntentSenderResult(
      int resultCode, Intent data) throws Exception {
    ClassLoader loader = Thread.currentThread().getContextClassLoader();
    if (loader == null) {
      loader = ShadowCommissioningResult.class.getClassLoader();
    }
    return GmsHome.getOrCreate().fromIntentSenderResult(loader, resultCode, data);
  }
}
