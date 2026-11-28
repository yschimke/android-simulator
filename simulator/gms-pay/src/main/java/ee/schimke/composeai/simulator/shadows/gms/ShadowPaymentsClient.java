package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.pay.GmsPay;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.wallet.PaymentsClient} routing {@code isReadyToPay} and
 * {@code loadPaymentData} to {@link GmsPay}.
 */
@Implements(className = ShadowPaymentsClient.PAYMENTS_CLIENT, isInAndroidSdk = false)
public class ShadowPaymentsClient {

  public static final String PAYMENTS_CLIENT = "com.google.android.gms.wallet.PaymentsClient";
  private static final String TASK = "com.google.android.gms.tasks.Task";
  private static final String IS_READY_TO_PAY_REQUEST =
      "com.google.android.gms.wallet.IsReadyToPayRequest";
  private static final String PAYMENT_DATA_REQUEST =
      "com.google.android.gms.wallet.PaymentDataRequest";

  @RealObject private Object realClient;

  @Implementation
  protected @ClassName(TASK) Object isReadyToPay(
      @ClassName(IS_READY_TO_PAY_REQUEST) Object request) {
    ClassLoader loader =
        realClient != null
            ? realClient.getClass().getClassLoader()
            : ShadowPaymentsClient.class.getClassLoader();
    return GmsPay.getOrCreate().handleIsReadyToPay(loader);
  }

  @Implementation
  protected @ClassName(TASK) Object loadPaymentData(
      @ClassName(PAYMENT_DATA_REQUEST) Object request) {
    ClassLoader loader =
        realClient != null
            ? realClient.getClass().getClassLoader()
            : ShadowPaymentsClient.class.getClassLoader();
    return GmsPay.getOrCreate().handleLoadPaymentData(loader);
  }
}
