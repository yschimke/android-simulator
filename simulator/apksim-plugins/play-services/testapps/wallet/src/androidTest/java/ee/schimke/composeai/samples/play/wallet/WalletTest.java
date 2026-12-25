package ee.schimke.composeai.samples.play.wallet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.google.android.gms.pay.PayClient;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Google Pay and Google Wallet's passes, with a made-up card. */
@RunWith(AndroidJUnit4.class)
public class WalletTest extends InApp {
  @Test
  public void whetherItIsReady() throws Exception {
    assertEquals("ok", pay("ready off"));
    assertEquals("ready false", after(() -> activity.readyToPay(MainActivity.ready().toString())));
    pay("ready on");
    JSONObject old = MainActivity.put(MainActivity.ready(), "apiVersion", 1);
    assertEquals("ready error 10 isReadyToPay failed with 1 validation errors:\napiVersion must be 2", after(() -> activity.readyToPay(old.toString())));
    JSONObject noCard = MainActivity.put(MainActivity.ready(), "allowedPaymentMethods", new JSONArray("[{\"type\": \"PAYPAL\"}]"));
    assertEquals("ready false", after(() -> activity.readyToPay(noCard.toString())));
  }

  @Test
  public void aPaymentHasACardAndAToken() throws Exception {
    JSONObject data = paid(MainActivity.payment());
    JSONObject method = data.getJSONObject("paymentMethodData");
    assertEquals(2, data.getInt("apiVersion"));
    assertEquals("CARD", method.getString("type"));
    assertEquals("VISA", method.getJSONObject("info").getString("cardNetwork"));
    assertEquals("1111", method.getJSONObject("info").getString("cardDetails"));
    assertFalse(method.getJSONObject("info").has("billingAddress"));
    assertEquals("PAYMENT_GATEWAY", method.getJSONObject("tokenizationData").getString("type"));
    assertEquals("examplePaymentMethodToken", method.getJSONObject("tokenizationData").getString("token"));
    assertFalse(data.has("email"));
    assertFalse(data.has("shippingAddress"));
    assertTrue(pay(""), pay("").contains(" paid=1 "));
  }

  @Test
  public void aPaymentThroughTheHelper() throws Exception {
    String shown = after(() -> {
      if (!activity.payWithHelper(MainActivity.payment())) activity.result = "no helper";
    });
    assumeTrue(!shown.equals("no helper"));
    assertTrue(shown, shown.startsWith("paid "));
    pay("sheet error");
    assertEquals("pay error 8 A made-up error.", after(() -> activity.payWithHelper(MainActivity.payment())));
  }

  @Test
  public void aPaymentHasWhatWasAskedFor() throws Exception {
    JSONObject request = MainActivity.payment();
    JSONObject card = request.getJSONArray("allowedPaymentMethods").getJSONObject(0);
    card.getJSONObject("parameters").put("billingAddressRequired", true).put("assuranceDetailsRequired", true)
        .put("billingAddressParameters", new JSONObject("{\"format\": \"FULL\", \"phoneNumberRequired\": true}"));
    request.put("emailRequired", true).put("shippingAddressRequired", true)
        .put("shippingAddressParameters", new JSONObject("{\"allowedCountryCodes\": [\"DE\", \"FR\"]}"));
    JSONObject data = paid(request);
    JSONObject info = data.getJSONObject("paymentMethodData").getJSONObject("info");
    assertTrue(info.getJSONObject("assuranceDetails").getBoolean("accountVerified"));
    assertTrue(info.getJSONObject("billingAddress").has("address1"));
    assertTrue(info.getJSONObject("billingAddress").has("phoneNumber"));
    assertTrue(data.getString("email").endsWith("@example.com"));
    assertEquals("DE", data.getJSONObject("shippingAddress").getString("countryCode"));
    assertFalse(data.getJSONObject("shippingAddress").has("phoneNumber"));
  }

  @Test
  public void theCardAndTheTokenAreTheCommands() throws Exception {
    assertEquals("ok", pay("card mastercard 4444"));
    assertEquals("ok", pay("token tok_test"));
    JSONObject method = paid(MainActivity.payment()).getJSONObject("paymentMethodData");
    assertEquals("MASTERCARD •••• 4444", method.getString("description"));
    assertEquals("tok_test", method.getJSONObject("tokenizationData").getString("token"));
    pay("card amex 0005");  // the app takes none
    assertEquals("MASTERCARD", paid(MainActivity.payment()).getJSONObject("paymentMethodData").getJSONObject("info").getString("cardNetwork"));
  }

  @Test
  public void aDirectTokenIsJson() throws Exception {
    JSONObject request = MainActivity.payment();
    request.getJSONArray("allowedPaymentMethods").getJSONObject(0).put("tokenizationSpecification",
        new JSONObject("{\"type\": \"DIRECT\", \"parameters\": {\"protocolVersion\": \"ECv2\", \"publicKey\": \"key\"}}"));
    JSONObject token = paid(request).getJSONObject("paymentMethodData").getJSONObject("tokenizationData");
    assertEquals("DIRECT", token.getString("type"));
    assertEquals("ECv2", new JSONObject(token.getString("token")).getString("protocolVersion"));
  }

  @Test
  public void noPayment() throws Exception {
    pay("sheet cancel");
    assertEquals("pay canceled", after(() -> activity.pay(MainActivity.payment())));
    pay("sheet error 405");
    assertEquals("pay error 405 A made-up error.", after(() -> activity.pay(MainActivity.payment())));
    pay("sheet ok");
    JSONObject wrong = MainActivity.payment();
    wrong.getJSONObject("transactionInfo").put("totalPrice", "12.5");
    String shown = after(() -> activity.pay(wrong));
    assertTrue(shown, shown.startsWith("pay error 10 loadPaymentData failed with 1 validation errors:\ntransactionInfo.totalPrice"));
  }

  @Test
  public void theButtonIsOnTheScreen() throws Exception {
    assertEquals("Buy with Google Pay", ((TextView) activity.payButton.getChildAt(0)).getText().toString());
    String shown = after(() -> activity.payButton.getChildAt(0).performClick());
    assertTrue(shown, shown.startsWith("paid "));
  }

  @Test
  public void aCardIsScanned() throws Exception {
    assertEquals("scanned 4111111111111111 12/2030", after(activity::scan));
    pay("sheet cancel");
    assertEquals("scan canceled", after(activity::scan));
  }

  @Test
  public void passesAreSaved() throws Exception {
    assertEquals(PayClient.ProductName.GOOGLE_WALLET, activity.wallet.getProductName());
    assertEquals("passes 0", after(activity::passesAvailable));
    assertEquals("saved -1", after(() -> activity.savePass(MainActivity.pass())));
    assertEquals("saved -1", after(() -> activity.savePassJwt(MainActivity.pass())));
    assertTrue(pay(""), pay("").endsWith(" saved=[genericObjects 1234.ticket, genericObjects 1234.ticket]"));
    assertEquals("saved 2 Not passes: No value for payload", after(() -> activity.savePass(new JSONObject())));
    pay("passes cancel");
    assertEquals("saved 0", after(() -> activity.savePass(MainActivity.pass())));
    pay("passes error");
    assertEquals("saved 2 A made-up error.", after(() -> activity.savePass(MainActivity.pass())));
  }

  @Test
  public void passesMayNotBeThere() throws Exception {
    pay("passes off");
    assertEquals("passes 2", after(activity::passesAvailable));
    assertEquals("saved 1", after(() -> activity.savePass(MainActivity.pass())));
  }

  @Test
  public void theCommandKnowsWhatItIsTold() throws Exception {
    for (String wrong : new String[] {"now", "ready", "ready maybe", "sheet fail", "sheet ok 3", "card", "card visa 12", "passes maybe"}) {
      assertTrue(wrong, pay(wrong).startsWith("usage: pay"));
    }
  }
}
