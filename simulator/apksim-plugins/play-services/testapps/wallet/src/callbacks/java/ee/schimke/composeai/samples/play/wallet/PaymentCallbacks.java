package ee.schimke.composeai.samples.play.wallet;

import com.google.android.gms.wallet.PaymentData;
import com.google.android.gms.wallet.callback.BasePaymentDataCallbacks;
import com.google.android.gms.wallet.callback.BasePaymentDataCallbacksService;
import com.google.android.gms.wallet.callback.IntermediatePaymentData;
import com.google.android.gms.wallet.callback.OnCompleteListener;
import com.google.android.gms.wallet.callback.PaymentAuthorizationResult;
import com.google.android.gms.wallet.callback.PaymentDataRequestUpdate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Adds shipping to the price once the address is known, and accepts a payment, or as many as it is told refuses first. */
public final class PaymentCallbacks extends BasePaymentDataCallbacksService {
  static final List<String> HEARD = new CopyOnWriteArrayList<>();

  @Override
  protected BasePaymentDataCallbacks createPaymentDataCallbacks() {
    return new BasePaymentDataCallbacks() {
      @Override
      public void onPaymentDataChanged(IntermediatePaymentData data, OnCompleteListener<PaymentDataRequestUpdate> done) {
        HEARD.add(data.toJson());
        done.complete(PaymentDataRequestUpdate.fromJson("""
            {"newTransactionInfo": {"totalPriceStatus": "FINAL", "totalPrice": "15.00", "currencyCode": "USD"}}"""));
      }

      @Override
      public void onPaymentAuthorized(PaymentData data, OnCompleteListener<PaymentAuthorizationResult> done) {
        HEARD.add(data.toJson());
        done.complete(PaymentAuthorizationResult.fromJson(MainActivity.refusals-- > 0 ? """
            {"transactionState": "ERROR", "error": {"reason": "PAYMENT_DATA_INVALID", "message": "Try another card", "intent": "PAYMENT_AUTHORIZATION"}}"""
            : """
            {"transactionState": "SUCCESS"}"""));
      }
    };
  }
}
