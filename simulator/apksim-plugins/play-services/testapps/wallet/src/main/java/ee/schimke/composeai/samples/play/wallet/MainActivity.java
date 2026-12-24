package ee.schimke.composeai.samples.play.wallet;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;
import android.util.Base64;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.ResolvableApiException;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.pay.Pay;
import com.google.android.gms.pay.PayClient;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.wallet.AutoResolveHelper;
import com.google.android.gms.wallet.IsReadyToPayRequest;
import com.google.android.gms.wallet.PaymentCardRecognitionIntentRequest;
import com.google.android.gms.wallet.PaymentCardRecognitionResult;
import com.google.android.gms.wallet.PaymentData;
import com.google.android.gms.wallet.PaymentDataRequest;
import com.google.android.gms.wallet.PaymentsClient;
import com.google.android.gms.wallet.Wallet;
import com.google.android.gms.wallet.WalletConstants;
import com.google.android.gms.wallet.button.ButtonConstants;
import com.google.android.gms.wallet.button.ButtonOptions;
import com.google.android.gms.wallet.button.PayButton;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Google Pay's button and payment sheet, and saving a pass, with in one line what was last heard. */
public final class MainActivity extends Activity {
  private static final int PAY = 1;
  private static final int SAVE = 2;
  private static final int SCAN = 3;

  /** How many payments the callbacks refuse before one. */
  static volatile int refusals;

  volatile String result;
  private TextView last;
  private PaymentsClient payments;
  PayClient wallet;
  PayButton payButton;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setFitsSystemWindows(true);
    last = new TextView(this);
    column.addView(last);
    payments = Wallet.getPaymentsClient(this, new Wallet.WalletOptions.Builder().setEnvironment(WalletConstants.ENVIRONMENT_TEST).build());
    wallet = Pay.getClient(this);
    payButton = new PayButton(this);
    payButton.initialize(ButtonOptions.newBuilder().setButtonType(ButtonConstants.ButtonType.BUY)
        .setAllowedPaymentMethods(methods(false).toString()).build());
    payButton.setOnClickListener(v -> pay(payment()));
    column.addView(payButton);
    button(column, "With callbacks", () -> pay(paymentWithCallbacks()));
    button(column, "Refused once", () -> {
      refusals = 1;
      pay(paymentWithCallbacks());
    });
    button(column, "Save pass", () -> savePass(pass()));
    button(column, "Scan card", this::scan);
    setContentView(column);
    readyToPay(ready().toString());
  }

  private void button(LinearLayout column, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setOnClickListener(v -> action.run());
    column.addView(b);
  }

  private void say(String line) {
    result = line;
    last.setText(line);
  }

  private static JSONArray methods(boolean tokenized) {
    try {
      return new JSONArray(tokenized
          ? """
            [{"type": "CARD", "parameters": {"allowedAuthMethods": ["PAN_ONLY", "CRYPTOGRAM_3DS"], "allowedCardNetworks": ["MASTERCARD", "VISA"]},
              "tokenizationSpecification": {"type": "PAYMENT_GATEWAY", "parameters": {"gateway": "example", "gatewayMerchantId": "id"}}}]"""
          : """
            [{"type": "CARD", "parameters": {"allowedAuthMethods": ["PAN_ONLY", "CRYPTOGRAM_3DS"], "allowedCardNetworks": ["MASTERCARD", "VISA"]}}]""");
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  static JSONObject json(String text) {
    try {
      return new JSONObject(text);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  static JSONObject put(JSONObject in, String name, Object value) {
    try {
      return in.put(name, value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  static JSONObject ready() {
    return put(json("{\"apiVersion\": 2, \"apiVersionMinor\": 0}"), "allowedPaymentMethods", methods(false));
  }

  static JSONObject payment() {
    return put(json("""
        {"apiVersion": 2, "apiVersionMinor": 0, "merchantInfo": {"merchantName": "Example Shop"},
         "transactionInfo": {"totalPriceStatus": "FINAL", "totalPrice": "12.00", "currencyCode": "USD", "countryCode": "US",
             "checkoutOption": "COMPLETE_IMMEDIATE_PURCHASE"}}"""), "allowedPaymentMethods", methods(true));
  }

  static JSONObject paymentWithCallbacks() {
    JSONObject request = payment();
    put(request, "shippingAddressRequired", true);
    put(request, "shippingOptionRequired", true);
    put(request, "shippingOptionParameters", json("""
        {"defaultSelectedOptionId": "post", "shippingOptions": [{"id": "bike", "label": "Bike"}, {"id": "post", "label": "Post"}]}"""));
    try {
      return put(request, "callbackIntents", new JSONArray("[\"SHIPPING_ADDRESS\", \"PAYMENT_AUTHORIZATION\"]"));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  static JSONObject pass() {
    return json("""
        {"aud": "google", "typ": "savetowallet", "payload": {"genericObjects": [{"id": "1234.ticket", "classId": "1234.class"}]}}""");
  }

  void readyToPay(String request) {
    payments.isReadyToPay(IsReadyToPayRequest.fromJson(request)).addOnCompleteListener(t -> say("ready " + of(t)));
  }

  /** As apps did before client 20, which has no such method. False without it. */
  boolean payWithHelper(JSONObject request) {
    try {
      AutoResolveHelper.class.getMethod("resolveTask", Task.class, Activity.class, int.class)
          .invoke(null, payments.loadPaymentData(PaymentDataRequest.fromJson(request.toString())), this, PAY);
      return true;
    } catch (NoSuchMethodException e) {
      return false;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  void pay(JSONObject request) {
    payments.loadPaymentData(PaymentDataRequest.fromJson(request.toString())).addOnCompleteListener(t -> {
      if (t.getException() instanceof ResolvableApiException e) {
        try {
          e.startResolutionForResult(this, PAY);
        } catch (IntentSender.SendIntentException gone) {
          say("pay " + gone);
        }
      } else {
        say("pay " + of(t));
      }
    });
  }

  void passesAvailable() {
    wallet.getPayApiAvailabilityStatus(PayClient.RequestType.SAVE_PASSES).addOnCompleteListener(t -> say("passes " + of(t)));
  }

  void savePass(JSONObject pass) {
    wallet.savePasses(pass.toString(), this, SAVE);
  }

  void savePassJwt(JSONObject pass) {
    wallet.savePassesJwt("e30." + Base64.encodeToString(pass.toString().getBytes(), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING) + ".c2ln", this, SAVE);
  }

  void scan() {
    payments.getPaymentCardRecognitionIntent(PaymentCardRecognitionIntentRequest.getDefaultInstance()).addOnCompleteListener(t -> {
      if (!t.isSuccessful()) {
        say("scan " + of(t));
        return;
      }
      PendingIntent intent = t.getResult().getPaymentCardRecognitionPendingIntent();
      try {
        startIntentSenderForResult(intent.getIntentSender(), SCAN, null, 0, 0, 0);
      } catch (IntentSender.SendIntentException e) {
        say("scan " + e);
      }
    });
  }

  private static String of(Task<?> task) {
    if (task.isSuccessful()) return String.valueOf(task.getResult());
    return task.getException() instanceof ApiException e ? "error " + e.getStatusCode() + " " + e.getStatus().getStatusMessage()
        : String.valueOf(task.getException());
  }

  @Override
  protected void onActivityResult(int request, int code, Intent data) {
    super.onActivityResult(request, code, data);
    switch (request) {
      case PAY -> {
        if (code == RESULT_OK) {
          say("paid " + PaymentData.getFromIntent(data).toJson());
        } else if (code == AutoResolveHelper.RESULT_ERROR) {
          Status status = AutoResolveHelper.getStatusFromIntent(data);
          say("pay error " + status.getStatusCode() + " " + status.getStatusMessage());
        } else {
          say("pay canceled");
        }
      }
      case SAVE -> say("saved " + code + (data != null && data.hasExtra(PayClient.EXTRA_API_ERROR_MESSAGE)
          ? " " + data.getStringExtra(PayClient.EXTRA_API_ERROR_MESSAGE) : ""));
      default -> {
        if (code != RESULT_OK) {
          say("scan canceled");
          return;
        }
        PaymentCardRecognitionResult card = PaymentCardRecognitionResult.getFromIntent(data);
        say("scanned " + card.getPan() + " " + card.getCreditCardExpirationDate().getMonth() + "/" + card.getCreditCardExpirationDate().getYear());
      }
    }
  }
}
