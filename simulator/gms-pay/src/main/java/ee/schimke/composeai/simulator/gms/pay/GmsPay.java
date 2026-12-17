package ee.schimke.composeai.simulator.gms.pay;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.Navigator;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Google Pay & Wallet ({@code com.google.android.gms.wallet}
 * {@code PaymentsClient} and {@code com.google.android.gms.pay} {@code PayClient}).
 *
 * <p>Controlled via the simulator {@code pay} command to toggle {@code isReadyToPay}, payment sheet
 * outcomes, synthetic card/token details, and Google Wallet pass save results.
 */
public final class GmsPay {

  public static final int PAY_API_AVAILABLE = 0;
  public static final int PAY_API_NOT_ELIGIBLE = 2;
  public static final int SAVE_PASSES_API_UNAVAILABLE = 1;
  public static final int SAVE_PASSES_ERROR = 2;

  static {
    PlayServices.registerSimulatedApi(GmsPay::isPayClient);
  }

  static boolean isPayClient(Object api) {
    if (api == null) return false;
    String cls = api.getClass().getName();
    if ("com.google.android.gms.wallet.PaymentsClient".equals(cls)) return true;
    for (Class<?> iface : api.getClass().getInterfaces()) {
      if ("com.google.android.gms.pay.PayClient".equals(iface.getName())) return true;
    }
    return false;
  }

  private static volatile GmsPay active;

  private final Application app;
  private final Executor main;
  @FunctionalInterface
  private interface ResultDeliverer {
    void deliver(Activity requester, int requestCode, int resultCode, Intent data);
  }

  private volatile ResultDeliverer resultDeliverer;

  /** The card a payment returns unless the {@code pay} command or {@code --state} says otherwise. */
  public static final String DEFAULT_CARD_NETWORK = "VISA";

  public static final String DEFAULT_CARD_LAST4 = "4242";
  public static final String DEFAULT_PAYMENT_TOKEN = "sim-google-pay-token";

  private volatile boolean readyToPay = true;
  private volatile boolean payApiAvailable = true;
  private volatile String nextOutcome = "ok"; // ok, canceled, error, developer_error
  private volatile String cardNetwork = DEFAULT_CARD_NETWORK;
  private volatile String cardLast4 = DEFAULT_CARD_LAST4;
  private volatile String paymentToken = DEFAULT_PAYMENT_TOKEN;
  private volatile String savePassesOutcome = "ok"; // ok, canceled, error

  private final List<String> savedPasses = Collections.synchronizedList(new ArrayList<>());

  private GmsPay(Application app, Executor main) {
    this.app = app;
    this.main = main;
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("pay");

  public static GmsPay install(Application app) {
    return install(app, (Navigator) null);
  }

  public static GmsPay install(Application app, Navigator navigator) {
    GmsPay engine = installEngine(app);
    if (navigator != null) {
      engine.resultDeliverer = navigator::deliverResult;
    }
    return engine;
  }

  public static GmsPay install(
      Application app, ee.schimke.composeai.simulator.plugin.PluginSessionContext context) {
    GmsPay engine = installEngine(app);
    if (context != null) {
      engine.resultDeliverer = context::deliverActivityResult;
    }
    return engine;
  }

  private static GmsPay installEngine(Application app) {
    GmsPay existing = active;
    if (existing != null && existing.app == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    GmsPay engine = new GmsPay(app, handler::post);
    active = engine;
    return engine;
  }

  static GmsPay installForTest(Executor main) {
    GmsPay engine = new GmsPay(null, main);
    active = engine;
    return engine;
  }

  public static GmsPay current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static GmsPay getOrCreate() {
    GmsPay cur = active;
    if (cur != null) return cur;
    Executor exec = defaultMainExecutor();
    GmsPay created = new GmsPay(null, exec);
    active = created;
    return created;
  }

  private static Executor defaultMainExecutor() {
    try {
      Looper mainLooper = Looper.getMainLooper();
      if (mainLooper != null) {
        Handler h = new Handler(mainLooper);
        return h::post;
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return Runnable::run;
  }

  Executor mainExecutor() {
    return main;
  }

  public boolean isReadyToPay() {
    return readyToPay;
  }

  /** The app has asked Pay for something: whether it can pay, a payment, or its Pay client. */
  private volatile boolean used;

  /** Whether the app has used Pay this session: its control panel's "in use". */
  public boolean inUse() {
    return used;
  }

  public boolean isPayApiAvailable() {
    return payApiAvailable;
  }

  public String nextOutcome() {
    return nextOutcome;
  }

  public String savePassesOutcome() {
    return savePassesOutcome;
  }

  public List<String> savedPassesSnapshot() {
    synchronized (savedPasses) {
      return new ArrayList<>(savedPasses);
    }
  }

  /** Builds a standard Google Pay PaymentData JSON response string. */
  public String buildPaymentDataJson() {
    try {
      JSONObject info =
          new JSONObject().put("cardNetwork", cardNetwork).put("cardDetails", cardLast4);
      JSONObject tokenization =
          new JSONObject().put("type", "PAYMENT_GATEWAY").put("token", paymentToken);
      JSONObject methodData =
          new JSONObject()
              .put("type", "CARD")
              .put("description", cardNetwork + " •••• " + cardLast4)
              .put("info", info)
              .put("tokenizationData", tokenization);
      return new JSONObject()
          .put("apiVersion", 2)
          .put("apiVersionMinor", 0)
          .put("paymentMethodData", methodData)
          .toString();
    } catch (JSONException e) {
      return "{\"apiVersion\":2,\"apiVersionMinor\":0}";
    }
  }

  /** Handles {@code PaymentsClient.isReadyToPay(IsReadyToPayRequest)}. */
  public Object handleIsReadyToPay(ClassLoader loader) {
    used = true;
    Exception psErr = GmsPayTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsPayTasks.deferredFailure(loader, main, psErr);
    }
    if (PlayServices.onWatch()) {
      // Wear OS 6's Play services refuses any request, a valid one too, as a developer error.
      return GmsPayTasks.deferredFailure(
          loader,
          main,
          GmsPayTasks.apiException(loader, 10, "isReadyToPay failed with 1 validation errors:"));
    }
    return GmsPayTasks.deferredResult(loader, main, readyToPay);
  }

  /** Handles {@code PaymentsClient.loadPaymentData(PaymentDataRequest)}. */
  public Object handleLoadPaymentData(ClassLoader loader) {
    used = true;
    Exception psErr = GmsPayTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsPayTasks.deferredFailure(loader, main, psErr);
    }
    switch (nextOutcome) {
      case "canceled":
        return GmsPayTasks.deferredFailure(
            loader,
            main,
            GmsPayTasks.apiException(
                loader, GmsPayTasks.STATUS_CANCELED, "User canceled Google Pay"));
      case "developer_error":
        return GmsPayTasks.deferredFailure(
            loader,
            main,
            GmsPayTasks.apiException(
                loader, GmsPayTasks.STATUS_DEVELOPER_ERROR, "Invalid Google Pay request"));
      case "error":
        return GmsPayTasks.deferredFailure(
            loader,
            main,
            GmsPayTasks.apiException(loader, GmsPayTasks.STATUS_ERROR, "Google Pay error"));
      default:
        Object paymentData = buildPaymentData(loader, buildPaymentDataJson());
        if (paymentData == null) {
          return GmsPayTasks.deferredFailure(
              loader,
              main,
              GmsPayTasks.apiException(
                  loader, GmsPayTasks.STATUS_ERROR, "Failed to construct PaymentData"));
        }
        return GmsPayTasks.deferredResult(loader, main, paymentData);
    }
  }

  private static Object buildPaymentData(ClassLoader loader, String json) {
    try {
      Class<?> cls = Class.forName("com.google.android.gms.wallet.PaymentData", false, loader);
      Method fromJson = cls.getMethod("fromJson", String.class);
      fromJson.setAccessible(true);
      return fromJson.invoke(null, json);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  /** Creates a simulated {@code com.google.android.gms.pay.PayClient} proxy. */
  public Object createPayClient(ClassLoader loader) {
    used = true;
    try {
      Class<?> iface = Class.forName("com.google.android.gms.pay.PayClient", false, loader);
      if (!iface.isInterface()) return null;
      Object proxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {iface},
              (p, method, args) -> {
                String name = method.getName();
                Object[] safeArgs = args == null ? new Object[0] : args;
                switch (name) {
                  case "toString":
                    return "SimulatedPayClient";
                  case "hashCode":
                    return System.identityHashCode(p);
                  case "equals":
                    return safeArgs.length == 1 && p == safeArgs[0];
                  case "getPayApiAvailabilityStatus":
                    return handlePayApiAvailabilityStatus(loader);
                  case "savePasses":
                  case "savePassesJwt":
                    handleSavePasses(safeArgs);
                    return null;
                  default:
                    return defaultReturn(method.getReturnType(), loader);
                }
              });
      return proxy;
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object handlePayApiAvailabilityStatus(ClassLoader loader) {
    Exception psErr = GmsPayTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsPayTasks.deferredFailure(loader, main, psErr);
    }
    return GmsPayTasks.deferredResult(
        loader, main, payApiAvailable ? PAY_API_AVAILABLE : PAY_API_NOT_ELIGIBLE);
  }

  void handleSavePasses(Object[] args) {
    String payload = args.length > 0 && args[0] instanceof String ? (String) args[0] : "";
    Activity activity = args.length > 1 && args[1] instanceof Activity ? (Activity) args[1] : null;
    int requestCode = args.length > 2 && args[2] instanceof Integer ? (Integer) args[2] : 0;
    int resultCode;
    boolean isError = false;
    if (PlayServices.status(0) != PlayServices.SUCCESS || !payApiAvailable) {
      resultCode = SAVE_PASSES_API_UNAVAILABLE;
    } else {
      switch (savePassesOutcome) {
        case "canceled":
          resultCode = Activity.RESULT_CANCELED;
          break;
        case "error":
          resultCode = SAVE_PASSES_ERROR;
          isError = true;
          break;
        default:
          savedPasses.add(payload);
          resultCode = Activity.RESULT_OK;
          break;
      }
    }
    ResultDeliverer deliverer = this.resultDeliverer;
    if (deliverer != null && activity != null) {
      int finalResult = resultCode;
      boolean finalError = isError;
      main.execute(
          () -> {
            Intent data = new Intent();
            if (finalError) {
              data.putExtra("extra_api_error_message", "Simulated save error");
            }
            deliverer.deliver(activity, requestCode, finalResult, data);
          });
    }
  }

  private Object defaultReturn(Class<?> returnType, ClassLoader loader) {
    if ("com.google.android.gms.tasks.Task".equals(returnType.getName())) {
      Exception psErr = GmsPayTasks.playServicesError(loader);
      if (psErr != null) return GmsPayTasks.deferredFailure(loader, main, psErr);
      return GmsPayTasks.deferredResult(loader, main, null);
    }
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    return null;
  }

  /**
   * Handles the simulator {@code pay} control command:
   *
   * <ul>
   *   <li>{@code readyToPay}: boolean — controls {@code PaymentsClient.isReadyToPay()}
   *   <li>{@code payApiAvailable}: boolean — controls {@code PayClient.getPayApiAvailabilityStatus}
   *   <li>{@code outcome}: {@code ok} | {@code canceled} | {@code error} | {@code developer_error}
   *   <li>{@code cardNetwork}, {@code cardLast4}, {@code paymentToken}: synthetic card details
   *   <li>{@code savePassesOutcome}: {@code ok} | {@code canceled} | {@code error}
   *   <li>{@code action: "clear"} resets defaults and clears saved passes
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    String action = c.optString("action", "");
    if ("clear".equalsIgnoreCase(action)) {
      readyToPay = true;
      payApiAvailable = true;
      nextOutcome = "ok";
      cardNetwork = DEFAULT_CARD_NETWORK;
      cardLast4 = DEFAULT_CARD_LAST4;
      paymentToken = DEFAULT_PAYMENT_TOKEN;
      savePassesOutcome = "ok";
      savedPasses.clear();
      return describe();
    }
    if (c.has("readyToPay")) readyToPay = c.getBoolean("readyToPay");
    if (c.has("payApiAvailable")) payApiAvailable = c.getBoolean("payApiAvailable");
    if (c.has("outcome")) {
      String normalized = c.getString("outcome").trim().toLowerCase(Locale.ROOT);
      switch (normalized) {
        case "ok":
        case "approved":
          nextOutcome = "ok";
          break;
        case "canceled":
        case "cancelled":
          nextOutcome = "canceled";
          break;
        case "developer_error":
          nextOutcome = "developer_error";
          break;
        case "error":
        case "declined":
          nextOutcome = "error";
          break;
        default:
          throw new IllegalArgumentException("Unknown pay outcome: " + normalized);
      }
    }
    if (c.has("savePassesOutcome")) {
      String normalized = c.getString("savePassesOutcome").trim().toLowerCase(Locale.ROOT);
      switch (normalized) {
        case "ok":
          savePassesOutcome = "ok";
          break;
        case "canceled":
        case "cancelled":
          savePassesOutcome = "canceled";
          break;
        case "error":
          savePassesOutcome = "error";
          break;
        default:
          throw new IllegalArgumentException("Unknown savePassesOutcome: " + normalized);
      }
    }
    if (c.has("cardNetwork")) cardNetwork = c.getString("cardNetwork");
    if (c.has("cardLast4")) cardLast4 = c.getString("cardLast4");
    if (c.has("paymentToken")) paymentToken = c.getString("paymentToken");
    return describe();
  }

  public JSONObject describe() throws JSONException {
    JSONArray passesArr = new JSONArray();
    synchronized (savedPasses) {
      for (String p : savedPasses) passesArr.put(p);
    }
    return new JSONObject()
        .put("readyToPay", readyToPay)
        .put("payApiAvailable", payApiAvailable)
        .put("outcome", nextOutcome)
        .put("cardNetwork", cardNetwork)
        .put("cardLast4", cardLast4)
        .put("paymentToken", paymentToken)
        .put("savePassesOutcome", savePassesOutcome)
        .put("savedPassesCount", passesArr.length());
  }
}
