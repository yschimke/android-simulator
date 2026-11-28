package ee.schimke.composeai.simulator.shadows.gms;

import android.app.Activity;
import android.content.Context;
import ee.schimke.composeai.simulator.gms.pay.GmsPay;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.pay.Pay} returning a simulated {@code PayClient} backed
 * by {@link GmsPay}.
 */
@Implements(className = ShadowPay.PAY, isInAndroidSdk = false)
public class ShadowPay {

  public static final String PAY = "com.google.android.gms.pay.Pay";
  private static final String PAY_CLIENT = "com.google.android.gms.pay.PayClient";

  @Implementation
  protected static @ClassName(PAY_CLIENT) Object getClient(Activity activity) {
    ClassLoader loader =
        activity != null ? activity.getClassLoader() : ShadowPay.class.getClassLoader();
    return GmsPay.getOrCreate().createPayClient(loader);
  }

  @Implementation
  protected static @ClassName(PAY_CLIENT) Object getClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowPay.class.getClassLoader();
    return GmsPay.getOrCreate().createPayClient(loader);
  }
}
