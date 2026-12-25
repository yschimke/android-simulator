package ee.schimke.composeai.samples.play.wallet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** A payment whose app is asked while the sheet is there. */
@RunWith(AndroidJUnit4.class)
public class CallbacksTest extends InApp {
  @Before
  public void forget() {
    PaymentCallbacks.HEARD.clear();
    MainActivity.refusals = 0;
  }

  @Test
  public void theAppsCallbacksAreAsked() throws Exception {
    JSONObject data = paid(MainActivity.paymentWithCallbacks());
    assertEquals("post", data.getJSONObject("shippingOptionData").getString("id"));
    assertEquals(PaymentCallbacks.HEARD.toString(), 2, PaymentCallbacks.HEARD.size());
    JSONObject opened = new JSONObject(PaymentCallbacks.HEARD.get(0));
    assertEquals("INITIALIZE", opened.getString("callbackTrigger"));
    assertEquals("US", opened.getJSONObject("shippingAddress").getString("countryCode"));
    assertFalse(opened.getJSONObject("shippingAddress").has("name"));
    assertEquals("post", opened.getJSONObject("shippingOptionData").getString("id"));
    assertEquals(data.toString(), new JSONObject(PaymentCallbacks.HEARD.get(1)).toString());

    MainActivity.refusals = 1;
    assertEquals("pay canceled", after(() -> activity.pay(MainActivity.paymentWithCallbacks())));
  }
}
