package ee.schimke.composeai.simulator.apksim.play.wallet;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;

import android.app.Application;
import android.app.PendingIntent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** {@code IOwService}, the service behind {@code PaymentsClient}. Its calls are one way, and answered through a callback. */
final class WalletService extends GmsBinder {
  private static final String CALLBACKS = "com.google.android.gms.wallet.internal.IWalletServiceCallbacks";

  private static final int TX_IS_READY_TO_PAY = 14;
  private static final int TX_LOAD_PAYMENT_DATA = 19;
  private static final int TX_CARD_RECOGNITION = 24;
  private static final int TX_PAYMENT_METADATA = 26;
  private static final int CB_READY_TO_PAY = 9;
  private static final int CB_PAYMENT_DATA = 14;
  private static final int CB_CARD_RECOGNITION = 19;
  private static final int CB_PAYMENT_METADATA = 21;

  private static final int DEVELOPER_ERROR = 10;
  private static final int API_NOT_CONNECTED = 17;

  private final Application app;

  WalletService(Application app) {
    super("com.google.android.gms.wallet.internal.IOwService",
        List.of("wallet", "wallet_payment_dynamic_update", "wallet_get_payment_card_recognition_intent"));
    this.app = app;
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    if (code != TX_IS_READY_TO_PAY && code != TX_LOAD_PAYMENT_DATA && code != TX_CARD_RECOGNITION && code != TX_PAYMENT_METADATA) {
      return false;
    }
    SafeParcels.Fields request = readArgument(data);
    String json = switch (code) {
      case TX_IS_READY_TO_PAY -> request.string(8);
      case TX_LOAD_PAYMENT_DATA -> request.string(10);
      default -> null;
    };
    if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data);  // the environment, the package and the like
    IBinder callback = data.readStrongBinder();
    switch (code) {
      case TX_IS_READY_TO_PAY -> readyToPay(json, callback);
      case TX_LOAD_PAYMENT_DATA -> loadPaymentData(json, callback);
      case TX_CARD_RECOGNITION -> tell(callback, CB_CARD_RECOGNITION, STATUS_SUCCESS, null, null, p -> {
        p.writeInt(1);
        PendingIntent scan = Wallet.screen(Wallet::scanCard);
        int o = beginSafeParcel(p);
        writeParcelableField(p, 1, out -> scan.writeToParcel(out, 0));
        finishSafeParcel(p, o);
      });
      default -> tell(callback, CB_PAYMENT_METADATA, API_NOT_CONNECTED, "Payment metadata is not there.", null, p -> p.writeInt(0));
    }
    return true;
  }

  private void readyToPay(String json, IBinder callback) {
    String wrong = null;
    boolean card = true;
    if (Wallet.onWatch(app)) wrong = refusal("isReadyToPay", List.of("this device cannot pay"));  // whatever is asked
    else if (json != null) {
      try {
        JSONObject request = new JSONObject(json);
        List<String> problems = PayRequests.problems(request);
        if (!problems.isEmpty()) wrong = refusal("isReadyToPay", problems);
        else card = PayRequests.card(request) != null;
      } catch (JSONException e) {
        wrong = refusal("isReadyToPay", List.of("not JSON: " + e.getMessage()));
      }
    }
    boolean ready = wrong == null && card && Wallet.ready();
    tell(callback, CB_READY_TO_PAY, wrong == null ? STATUS_SUCCESS : DEVELOPER_ERROR, wrong, null, p -> p.writeInt(ready ? 1 : 0));
  }

  private void loadPaymentData(String json, IBinder callback) {
    JSONObject request = null;
    String wrong;
    try {
      if (json == null) {
        wrong = refusal("loadPaymentData", List.of("only a request made by PaymentDataRequest.fromJson is answered here"));
      } else {
        request = new JSONObject(json);
        List<String> problems = PayRequests.paymentProblems(request);
        if (problems.isEmpty() && PayRequests.card(request) == null) problems = List.of("only a payment with a CARD is answered here");
        wrong = problems.isEmpty() ? null : refusal("loadPaymentData", problems);
      }
    } catch (JSONException e) {
      wrong = refusal("loadPaymentData", List.of("not JSON: " + e.getMessage()));
    }
    if (wrong != null) {
      tell(callback, CB_PAYMENT_DATA, DEVELOPER_ERROR, wrong, null, p -> p.writeInt(0));
      return;
    }
    JSONObject asked = request;
    PendingIntent sheet = Wallet.screen((over, answer) -> new Payment(app, asked, over, answer).start());
    tell(callback, CB_PAYMENT_DATA, STATUS_RESOLUTION_REQUIRED, "The payment sheet is needed.", sheet, p -> p.writeInt(0));
  }

  /** Google's message, which few apps show: so it is in the log too. */
  private static String refusal(String call, List<String> problems) {
    String message = call + " failed with " + problems.size() + " validation errors:\n" + String.join("\n", problems);
    System.err.println("[apksim] Google Pay: " + message);
    return message;
  }

  private static void tell(IBinder callback, int code, int status, String message, PendingIntent resolution, Consumer<Parcel> result) {
    send(callback, CALLBACKS, code, p -> {
      p.writeInt(1);
      writeStatus(p, status, message, resolution);
      result.accept(p);
      p.writeInt(1);
      new Bundle().writeToParcel(p, 0);
    });
  }
}
