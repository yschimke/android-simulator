package ee.schimke.composeai.simulator.gms.pay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.pay.PayClient;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.wallet.PaymentData;
import ee.schimke.composeai.simulator.LaunchState;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsPayTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsPay pay;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    pay = GmsPay.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    LaunchState.reset();
    GmsPay.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void isReadyToPayReflectsToggleAndPlayServicesState() throws Exception {
    Task<?> t1 = (Task<?>) pay.handleIsReadyToPay(loader);
    assertFalse(t1.isComplete());
    drain();
    assertTrue(t1.isSuccessful());
    assertEquals(Boolean.TRUE, t1.getResult());

    pay.command(new JSONObject().put("readyToPay", false));
    Task<?> t2 = (Task<?>) pay.handleIsReadyToPay(loader);
    drain();
    assertTrue(t2.isSuccessful());
    assertEquals(Boolean.FALSE, t2.getResult());

    PlayServices.set(PlayServices.State.NONE);
    Task<?> t3 = (Task<?>) pay.handleIsReadyToPay(loader);
    drain();
    assertFalse(t3.isSuccessful());
    assertTrue(t3.getException() instanceof ApiException);
  }

  @Test
  public void loadPaymentDataReturnsSyntheticTokenAndHonorsOutcomes() throws Exception {
    pay.command(
        new JSONObject()
            .put("cardNetwork", "MASTERCARD")
            .put("cardLast4", "9999")
            .put("paymentToken", "tok-test-123"));
    Task<?> ok = (Task<?>) pay.handleLoadPaymentData(loader);
    drain();
    assertTrue(ok.isSuccessful());
    PaymentData pd = (PaymentData) ok.getResult();
    assertNotNull(pd);
    JSONObject parsed = new JSONObject(pd.toJson());
    JSONObject methodData = parsed.getJSONObject("paymentMethodData");
    assertEquals("MASTERCARD", methodData.getJSONObject("info").getString("cardNetwork"));
    assertEquals("9999", methodData.getJSONObject("info").getString("cardDetails"));
    assertEquals(
        "tok-test-123", methodData.getJSONObject("tokenizationData").getString("token"));

    pay.command(new JSONObject().put("outcome", "canceled"));
    Task<?> canceled = (Task<?>) pay.handleLoadPaymentData(loader);
    drain();
    assertFalse(canceled.isSuccessful());
    assertEquals(
        GmsPayTasks.STATUS_CANCELED, ((ApiException) canceled.getException()).getStatusCode());
  }

  @Test
  public void payClientAvailabilityAndSavePasses() throws Exception {
    PayClient client = (PayClient) pay.createPayClient(loader);
    assertNotNull(client);
    assertTrue(PlayServices.isSimulatedApi(client));

    Task<Integer> avail = client.getPayApiAvailabilityStatus(1);
    drain();
    assertTrue(avail.isSuccessful());
    assertEquals(Integer.valueOf(GmsPay.PAY_API_AVAILABLE), avail.getResult());

    pay.command(new JSONObject().put("payApiAvailable", false));
    Task<Integer> unavail = client.getPayApiAvailabilityStatus(1);
    drain();
    assertEquals(Integer.valueOf(2), unavail.getResult());

    client.savePasses("{\"pass\":\"blocked-when-unavailable\"}", null, 100);
    assertTrue(pay.savedPassesSnapshot().isEmpty());

    pay.command(new JSONObject().put("payApiAvailable", true));
    PlayServices.set(PlayServices.State.NONE);
    client.savePasses("{\"pass\":\"blocked-when-gms-missing\"}", null, 100);
    assertTrue(pay.savedPassesSnapshot().isEmpty());

    PlayServices.set(PlayServices.State.INSTALLED);
    client.savePasses("{\"pass\":\"loyalty\"}", null, 100);
    assertEquals(1, pay.savedPassesSnapshot().size());
    assertEquals("{\"pass\":\"loyalty\"}", pay.savedPassesSnapshot().get(0));

    pay.command(new JSONObject().put("action", "clear"));
    assertTrue(pay.savedPassesSnapshot().isEmpty());
    assertTrue(pay.isReadyToPay());
  }

  @Test
  public void launchStateIsTheBaselineAndClearReturnsToIt() throws Exception {
    LaunchState.load(
        new JSONObject(
            "{\"pay\":[{\"readyToPay\":false},{\"cardNetwork\":\"AMEX\",\"cardLast4\":\"0005\"}]}"));
    GmsPay preset = GmsPay.installForTest(queue::add);
    JSONObject state = preset.describe();
    assertFalse(state.getBoolean("readyToPay"));
    assertEquals("AMEX", state.getString("cardNetwork"));
    assertFalse(LaunchState.remaining().containsKey("pay"));

    preset.command(new JSONObject().put("readyToPay", true).put("cardLast4", "1111"));
    JSONObject cleared = preset.command(new JSONObject().put("action", "clear"));
    assertFalse(cleared.getBoolean("readyToPay"));
    assertEquals("0005", cleared.getString("cardLast4"));
  }

  /** Wear OS 6 refuses isReadyToPay, a valid request too, as a developer error. */
  @Test
  public void aWatchRefusesIsReadyToPay() throws Exception {
    String before = System.getProperty("composeai.simulator.formFactor");
    System.setProperty("composeai.simulator.formFactor", "wear");
    try {
      Task<?> task = (Task<?>) pay.handleIsReadyToPay(loader);
      drain();
      com.google.android.gms.common.api.ApiException error =
          (com.google.android.gms.common.api.ApiException) task.getException();
      assertEquals(10, error.getStatusCode());
      assertEquals("10: isReadyToPay failed with 1 validation errors:", error.getMessage());
    } finally {
      if (before == null) System.clearProperty("composeai.simulator.formFactor");
      else System.setProperty("composeai.simulator.formFactor", before);
    }
  }
}
