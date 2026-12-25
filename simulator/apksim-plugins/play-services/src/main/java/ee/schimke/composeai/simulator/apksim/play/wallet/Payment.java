package ee.schimke.composeai.simulator.apksim.play.wallet;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.os.Bundle;
import android.os.Parcel;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One payment sheet, from the app's start of it to its result. An app that asks for callbacks hears of the address and
 * the shipping option when the sheet opens, and has the last word on the payment.
 */
final class Payment implements Application.ActivityLifecycleCallbacks {
  private static final int RESULT_ERROR = 1;  // AutoResolveHelper
  private static final int DEVELOPER_ERROR = 10;

  private final Application app;
  private final JSONObject request;
  private Activity over;  // or the one made after it
  private final ActivityResultHandler.ResultCallback answer;

  Payment(Application app, JSONObject request, Activity over, ActivityResultHandler.ResultCallback answer) {
    this.app = app;
    this.request = request;
    this.over = over;
    this.answer = answer;
  }

  void start() {
    app.registerActivityLifecycleCallbacks(this);
    if (!asksFor("SHIPPING_ADDRESS") && !asksFor("SHIPPING_OPTION") && !asksFor("OFFER")) {
      sheet(null);
      return;
    }
    try {
      JSONObject now = new JSONObject().put("callbackTrigger", "INITIALIZE");
      if (request.optBoolean("shippingAddressRequired") && asksFor("SHIPPING_ADDRESS")) {
        JSONObject address = PayRequests.shippingAddress(request);
        JSONObject part = new JSONObject();  // the rest is the app's only once the user pays
        for (String name : new String[] {"countryCode", "postalCode", "locality", "administrativeArea"}) part.put(name, address.get(name));
        now.put("shippingAddress", part);
      }
      if (request.optBoolean("shippingOptionRequired")) {
        String option = PayRequests.shippingOption(request);
        now.put("shippingOptionData", new JSONObject().put("id", option == null || option.isEmpty() ? "shipping_option_unselected" : option));
      }
      if (!PayCallbacks.ask(app, PayCallbacks.CHANGED, now, this::changed)) noService();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The app's PaymentDataRequestUpdate, null when its service failed. */
  private void changed(JSONObject update) {
    if (update == null) {
      failed(DEVELOPER_ERROR, "The app's payment data callback failed.");
      return;
    }
    try {
      if (update.has("newTransactionInfo")) request.put("transactionInfo", update.getJSONObject("newTransactionInfo"));
      if (update.has("newShippingOptionParameters")) {
        request.put("shippingOptionParameters", update.getJSONObject("newShippingOptionParameters"));
      }
    } catch (JSONException e) {
      failed(DEVELOPER_ERROR, "The app's update is not one: " + e.getMessage());
      return;
    }
    String error = error(update);
    if (error == null) sheet(null);
    else refused(error);
  }

  /** {@code problem} is what the app has against the payment so far. */
  private void sheet(String problem) {
    Wallet.How how = Wallet.sheet();
    if (!how.ask()) {
      end(how);
      return;
    }
    Sheet.<Wallet.How>show(over, (sheet, done) -> sheet.setTitle("Google Pay (made up)").setMessage(text(problem))
        .setPositiveButton(immediate() ? "Pay" : "Continue", (d, w) -> done.accept(Wallet.How.OK))
        .setNegativeButton("Cancel", (d, w) -> done.accept(null)),
        chosen -> end(chosen == null ? Wallet.How.CANCEL : chosen));
  }

  private String text(String problem) {
    JSONObject transaction = request.optJSONObject("transactionInfo");
    JSONObject merchant = request.optJSONObject("merchantInfo");
    StringBuilder text = new StringBuilder();
    if (problem != null) text.append(problem).append("\n\n");
    if (merchant != null && !merchant.optString("merchantName").isEmpty()) text.append(merchant.optString("merchantName")).append('\n');
    JSONArray items = transaction.optJSONArray("displayItems");
    for (int i = 0; items != null && i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      if (item != null) text.append(item.optString("label")).append("  ").append(item.optString("price")).append('\n');
    }
    if (!transaction.optString("totalPrice").isEmpty()) {
      text.append(transaction.optString("totalPriceLabel", "Total")).append("  ").append(transaction.optString("totalPrice")).append(' ')
          .append(transaction.optString("currencyCode")).append('\n');
    }
    String option = PayRequests.shippingOption(request);
    if (option != null) text.append("Shipping: ").append(option).append('\n');
    return text.append(PayRequests.network(request, Wallet.network())).append(" •••• ").append(Wallet.last4())
        .append("\n\nNothing is charged.").toString();
  }

  /** An app that wants the price paid at once says so; otherwise the user comes back to its own last page. */
  private boolean immediate() {
    return request.optJSONObject("transactionInfo").optString("checkoutOption").equals("COMPLETE_IMMEDIATE_PURCHASE");
  }

  private void end(Wallet.How how) {
    if (how.canceled()) {
      result(Activity.RESULT_CANCELED, new Intent());
      return;
    }
    if (how.error() != 0) {
      failed(how.error(), "A made-up error.");
      return;
    }
    JSONObject paid;
    try {
      paid = PayRequests.paymentData(request, PayRequests.network(request, Wallet.network()), Wallet.last4(), Wallet.token());
    } catch (JSONException e) {
      failed(DEVELOPER_ERROR, e.getMessage());
      return;
    }
    if (!asksFor("PAYMENT_AUTHORIZATION")) {
      paid(paid);
    } else if (!PayCallbacks.ask(app, PayCallbacks.AUTHORIZED, paid, result -> {
      if (result != null && result.optString("transactionState").equals("SUCCESS")) paid(paid);
      else refused(result == null ? "The app's service failed." : error(result));
    })) {
      noService();
    }
  }

  private void paid(JSONObject data) {
    Wallet.paid();
    result(Activity.RESULT_OK, new Intent().putExtra("com.google.android.gms.wallet.PaymentData",
        SafeParcels.bytes(p -> writePaymentData(p, data.toString()))));
  }

  static void writePaymentData(Parcel p, String json) {
    int o = beginSafeParcel(p);
    writeStringField(p, 7, json);
    finishSafeParcel(p, o);
  }

  /** The app has something against it: the sheet stays, with the app's words. With nobody to read them it is closed. */
  private void refused(String error) {
    if (Wallet.sheet().ask()) {
      sheet(error);
      return;
    }
    System.err.println("[apksim] Google Pay: the app refused the payment: " + error);
    end(Wallet.How.CANCEL);
  }

  /** The message of a PaymentDataError, or null for none. */
  private static String error(JSONObject from) {
    JSONObject error = from.optJSONObject("error");
    return error != null ? error.optString("message", error.optString("reason")) : from.has("transactionState") ? "The payment failed." : null;
  }

  private void noService() {
    String message = "The request has callbackIntents, and the app no service for " + PayCallbacks.ACTION;
    System.err.println("[apksim] Google Pay: " + message);
    failed(DEVELOPER_ERROR, message);
  }

  private void failed(int code, String message) {
    result(RESULT_ERROR, new Intent().putExtra("com.google.android.gms.common.api.AutoResolveHelper.status",
        SafeParcels.clientObject(app, "com.google.android.gms.common.api.Status", p -> GmsBinder.writeStatus(p, code, message, null))));
  }

  private void result(int code, Intent data) {
    app.unregisterActivityLifecycleCallbacks(this);
    answer.deliver(code, data);
  }

  /** A rotation while the app is asked something: the sheet that follows is over the new activity. */
  @Override
  public void onActivityResumed(Activity a) {
    if (over.isDestroyed() && a.getClass() == over.getClass()) over = a;
  }

  @Override
  public void onActivityCreated(Activity a, Bundle state) {}

  @Override
  public void onActivityStarted(Activity a) {}

  @Override
  public void onActivityPaused(Activity a) {}

  @Override
  public void onActivityStopped(Activity a) {}

  @Override
  public void onActivitySaveInstanceState(Activity a, Bundle state) {}

  @Override
  public void onActivityDestroyed(Activity a) {}

  private boolean asksFor(String callback) {
    JSONArray intents = request.optJSONArray("callbackIntents");
    for (int i = 0; intents != null && i < intents.length(); i++) if (callback.equals(intents.optString(i))) return true;
    return false;
  }
}
