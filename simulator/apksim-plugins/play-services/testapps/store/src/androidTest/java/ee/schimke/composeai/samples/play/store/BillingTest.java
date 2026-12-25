package ee.schimke.composeai.samples.play.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Buys without a screen; needs --start-activities, as billing opens an activity of its own in the app. */
@RunWith(AndroidJUnit4.class)
public class BillingTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private MainActivity activity;

  @Before
  public void launch() throws Exception {
    activity = (MainActivity) IN.startActivitySync(
        new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    assertEquals("connected 0 details=0 subs=0", next());
  }

  private String next() throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  private String after(Runnable action) throws InterruptedException {
    IN.runOnMainSync(action);
    return next();
  }

  private static String shell(String command) throws IOException {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(command))) {
      return new String(in.readAllBytes()).trim();
    }
  }

  @Test
  public void productsHavePrices() throws Exception {
    assertEquals("coin $1.99 1990000", after(() -> activity.describe("coin", "inapp")));
    assertEquals("ok", shell("apksim billing product '{\"id\":\"pro\",\"title\":\"Pro\",\"price\":\"$9.50\",\"period\":\"P1Y\",\"trial\":\"P7D\"}'"));
    assertEquals("Pro [base trial Free/P7D $9.50/P1Y] [base null $9.50/P1Y]", after(() -> activity.describe("pro", "subs")));
    assertEquals("details 0 none", after(() -> activity.describe("coin", "inapp")));
    assertEquals("country US", after(activity::country));
  }

  @Test
  public void aCoinIsBoughtAndUsedUp() throws Exception {
    assertEquals("updated 0 [coin purchased order]", after(() -> activity.buy("coin", "inapp")));
    // Already owned: the listener hears it with the newer clients, the call itself says so with 7.
    String again = after(() -> activity.buy("coin", "inapp"));
    assertTrue(again, again.equals("updated 7 []") || again.equals("flow 7"));
    assertEquals("owned 0 [coin purchased order]", after(activity::owned));
    assertEquals("consumed 0", after(activity::consume));
    assertEquals("consumed 8", after(activity::consume));
    assertEquals("owned 0 []", after(activity::owned));
  }

  @Test
  public void aSubscriptionIsAcknowledged() throws Exception {
    assertEquals("updated 0 [pro purchased renewing order]", after(() -> activity.buy("pro", "subs")));
    assertEquals("acknowledged 0", after(activity::acknowledge));
    assertEquals("owned 0 [pro purchased acknowledged renewing order]", after(() -> activity.owned("subs")));
    assertEquals("owned 0 []", after(activity::owned));
  }

  @Test
  public void aPurchaseIsPaidLater() throws Exception {
    assertEquals("ok", shell("apksim billing purchase pending"));
    assertEquals("updated 0 [coin pending]", after(() -> activity.buy("coin", "inapp")));
    activity.result = null;
    assertEquals("ok", shell("apksim billing complete coin"));
    assertEquals("updated 0 [coin purchased order]", next());
  }

  @Test
  public void aSubscriptionIsReplacedOnceTheNewOneIsPaid() throws Exception {
    after(() -> activity.buy("basic", "subs"));
    assertEquals("ok", shell("apksim billing purchase pending"));
    assertEquals("updated 0 [pro pending]", after(() -> activity.replaceWith("pro")));
    assertEquals("owned 0 [basic purchased renewing order, pro pending]", after(() -> activity.owned("subs")));
    activity.result = null;
    assertEquals("ok", shell("apksim billing complete pro"));
    next();
    assertEquals("owned 0 [pro purchased renewing order]", after(() -> activity.owned("subs")));
  }

  @Test
  public void aPurchaseIsNotMade() throws Exception {
    assertEquals("ok", shell("apksim billing purchase cancel"));
    assertEquals("updated 1 []", after(() -> activity.buy("coin", "inapp")));
    assertEquals("ok", shell("apksim billing purchase decline"));
    assertEquals("updated 6 []", after(() -> activity.buy("coin", "inapp")));
    assertEquals("owned 0 []", after(activity::owned));
  }

  @Test
  public void billingIsNotAvailable() throws Exception {
    after(() -> activity.buy("coin", "inapp"));
    assertEquals("ok", shell("apksim billing available off"));
    assertEquals("acknowledged 3", after(activity::acknowledge));
    assertEquals("consumed 3", after(activity::consume));
    assertEquals("details 3 none", after(() -> activity.describe("coin", "inapp")));
  }
}
