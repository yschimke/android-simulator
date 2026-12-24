package ee.schimke.composeai.samples.play.store;

import android.app.Activity;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.GetBillingConfigParams;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import com.google.android.gms.tasks.Task;
import com.google.android.play.core.appupdate.AppUpdateInfo;
import com.google.android.play.core.appupdate.AppUpdateManager;
import com.google.android.play.core.appupdate.AppUpdateManagerFactory;
import com.google.android.play.core.appupdate.AppUpdateOptions;
import com.google.android.play.core.install.InstallStateUpdatedListener;
import com.google.android.play.core.install.model.AppUpdateType;
import com.google.android.play.core.integrity.IntegrityManagerFactory;
import com.google.android.play.core.integrity.IntegrityServiceException;
import com.google.android.play.core.integrity.IntegrityTokenRequest;
import com.google.android.play.core.integrity.IntegrityTokenResponse;
import com.google.android.play.core.integrity.StandardIntegrityException;
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest;
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider;
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest;
import com.google.android.play.core.review.ReviewManager;
import com.google.android.play.core.review.ReviewManagerFactory;
import java.util.ArrayList;
import java.util.List;

/** A shop with a coin (used up), and a subscription, updates, a review and a token of Play Integrity, and in one line what the store last said. */
public class MainActivity extends Activity {
  static final String COIN = "coin";
  static final String PRO = "pro";

  /** The last answer, null while one is awaited. */
  volatile String result;
  private TextView text;
  private BillingClient client;
  private Purchase last;
  private AppUpdateManager updates;
  private AppUpdateInfo update;
  /** What the update's listener heard. */
  final List<String> installs = new ArrayList<>();
  private final InstallStateUpdatedListener installing = s -> {
    installs.add(s.installStatus() + " " + s.bytesDownloaded() + "/" + s.totalBytesToDownload());
    show("install " + s.installStatus());
  };

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(24, 160, 24, 24);
    text = new TextView(this);
    column.addView(text);
    button(column, "Coin", () -> buy(COIN, BillingClient.ProductType.INAPP));
    button(column, "Subscribe", () -> buy(PRO, BillingClient.ProductType.SUBS));
    button(column, "Use up", this::consume);
    button(column, "Owned", this::owned);
    button(column, "Connect", this::connect);
    button(column, "Look for update", this::lookForUpdate);
    button(column, "Update now", () -> update(AppUpdateType.IMMEDIATE));
    button(column, "Update meanwhile", () -> update(AppUpdateType.FLEXIBLE));
    button(column, "Restart", this::completeUpdate);
    button(column, "Review", this::review);
    button(column, "Integrity", () -> classicToken("0123456789abcdef0123456789abcdef"));
    button(column, "Put right", () -> putRight(5));
    setContentView(column);
    updates = AppUpdateManagerFactory.create(this);
    updates.registerListener(installing);
    client = BillingClient.newBuilder(this).setListener(this::updated)
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()).build();
    connect();
  }

  @Override
  protected void onDestroy() {
    client.endConnection();
    updates.unregisterListener(installing);
    super.onDestroy();
  }

  private static void button(LinearLayout column, String label, Runnable action) {
    Button b = new Button(column.getContext());
    b.setText(label);
    b.setAllCaps(false);
    b.setOnClickListener(v -> action.run());
    column.addView(b);
  }

  private void show(String line) {
    runOnUiThread(() -> {
      result = line;
      text.setText(line);
      android.util.Log.i("PlayStoreFixture", line);
    });
  }

  void connect() {
    result = null;
    client.startConnection(new BillingClientStateListener() {
      @Override
      public void onBillingSetupFinished(BillingResult r) {
        show("connected " + r.getResponseCode() + " details=" + feature(BillingClient.FeatureType.PRODUCT_DETAILS)
            + " subs=" + feature(BillingClient.FeatureType.SUBSCRIPTIONS));
      }

      @Override
      public void onBillingServiceDisconnected() {
        show("disconnected");
      }
    });
  }

  private int feature(String name) {
    return client.isFeatureSupported(name).getResponseCode();
  }

  interface Found {
    void found(ProductDetails details);
  }

  private void details(String id, String type, Found found) {
    result = null;
    client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(List.of(
        QueryProductDetailsParams.Product.newBuilder().setProductId(id).setProductType(type).build())).build(), (r, products) -> {
          List<ProductDetails> all = list(products);
          if (r.getResponseCode() != BillingClient.BillingResponseCode.OK || all.isEmpty()) show("details " + r.getResponseCode() + " none");
          else found.found(all.get(0));
        });
  }

  /** Billing 8 put the list into a result. */
  @SuppressWarnings("unchecked")
  private static List<ProductDetails> list(Object products) {
    if (products instanceof List<?> l) return (List<ProductDetails>) l;
    try {
      return (List<ProductDetails>) products.getClass().getMethod("getProductDetailsList").invoke(products);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  void describe(String id, String type) {
    details(id, type, d -> {
      if (d.getOneTimePurchaseOfferDetails() != null) {
        show(d.getTitle() + " " + d.getOneTimePurchaseOfferDetails().getFormattedPrice() + " "
            + d.getOneTimePurchaseOfferDetails().getPriceAmountMicros());
        return;
      }
      StringBuilder out = new StringBuilder(d.getTitle());
      for (ProductDetails.SubscriptionOfferDetails o : d.getSubscriptionOfferDetails()) {
        out.append(" [").append(o.getBasePlanId()).append(' ').append(o.getOfferId());
        for (ProductDetails.PricingPhase p : o.getPricingPhases().getPricingPhaseList()) {
          out.append(' ').append(p.getFormattedPrice()).append('/').append(p.getBillingPeriod());
        }
        out.append(']');
      }
      show(out.toString());
    });
  }

  void buy(String id, String type) {
    buy(id, type, null);
  }

  /** Changes the subscription last bought into another. */
  void replaceWith(String id) {
    buy(id, BillingClient.ProductType.SUBS,
        BillingFlowParams.SubscriptionUpdateParams.newBuilder().setOldPurchaseToken(last.getPurchaseToken()).build());
  }

  private void buy(String id, String type, BillingFlowParams.SubscriptionUpdateParams change) {
    details(id, type, d -> runOnUiThread(() -> {
      BillingFlowParams.ProductDetailsParams.Builder product = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d);
      if (d.getSubscriptionOfferDetails() != null) product.setOfferToken(d.getSubscriptionOfferDetails().get(0).getOfferToken());
      BillingFlowParams.Builder flow = BillingFlowParams.newBuilder()
          .setProductDetailsParamsList(List.of(product.build())).setObfuscatedAccountId("account");
      if (change != null) flow.setSubscriptionUpdateParams(change);
      BillingResult r = client.launchBillingFlow(this, flow.build());
      if (r.getResponseCode() != BillingClient.BillingResponseCode.OK) show("flow " + r.getResponseCode());
    }));
  }

  private void updated(BillingResult r, List<Purchase> purchases) {
    if (purchases != null && !purchases.isEmpty()) last = purchases.get(0);
    show("updated " + r.getResponseCode() + " " + lines(purchases));
  }

  private static List<String> lines(List<Purchase> purchases) {
    List<String> out = new ArrayList<>();
    if (purchases == null) return out;
    for (Purchase p : purchases) {
      out.add(p.getProducts().get(0) + (p.getPurchaseState() == Purchase.PurchaseState.PURCHASED ? " purchased" : " pending")
          + (p.isAcknowledged() ? " acknowledged" : "") + (p.isAutoRenewing() ? " renewing" : "")
          + (p.getOrderId() == null ? "" : " order"));
    }
    return out;
  }

  void owned() {
    owned(BillingClient.ProductType.INAPP);
  }

  void owned(String type) {
    result = null;
    client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build(),
        (r, purchases) -> show("owned " + r.getResponseCode() + " " + lines(purchases)));
  }

  void consume() {
    result = null;
    client.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(last == null ? "none" : last.getPurchaseToken()).build(),
        (r, token) -> show("consumed " + r.getResponseCode()));
  }

  void acknowledge() {
    result = null;
    client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(last.getPurchaseToken()).build(),
        r -> show("acknowledged " + r.getResponseCode()));
  }

  void country() {
    result = null;
    client.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build(),
        (r, config) -> show("country " + (config == null ? r.getResponseCode() : config.getCountryCode())));
  }

  private <T> void tell(Task<T> task, String what, Then<T> next) {
    result = null;
    task.addOnSuccessListener(next::then).addOnFailureListener(e -> show(what + " " + e.getMessage()));
  }

  interface Then<T> {
    void then(T result);
  }

  void lookForUpdate() {
    tell(updates.getAppUpdateInfo(), "no info", i -> {
      update = i;
      show("update " + i.updateAvailability() + " version=" + i.availableVersionCode() + " status=" + i.installStatus()
          + " staleness=" + i.clientVersionStalenessDays() + " priority=" + i.updatePriority()
          + " flexible=" + i.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) + " immediate=" + i.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE));
    });
  }

  /** With the update found last, whose result comes to onActivityResult. */
  void updateForResult(int type) {
    result = null;
    try {
      if (!updates.startUpdateFlowForResult(update, this, AppUpdateOptions.defaultOptions(type), 7)) show("not started");
    } catch (IntentSender.SendIntentException e) {
      show("not started: " + e);
    }
  }

  /** The same through the client's own activity. */
  void update(int type) {
    tell(updates.startUpdateFlow(update, this, AppUpdateOptions.defaultOptions(type)), "not updated", code -> show("flow " + code));
  }

  @Override
  protected void onActivityResult(int request, int code, Intent data) {
    super.onActivityResult(request, code, data);
    if (request == 7) show("result " + code);
  }

  void completeUpdate() {
    tell(updates.completeUpdate(), "not completed", nothing -> show("completing"));
  }

  void review() {
    ReviewManager reviews = ReviewManagerFactory.create(this);
    tell(reviews.requestReviewFlow(), "no review", info ->
        tell(reviews.launchReviewFlow(this, info), "no review", nothing -> show("reviewed")));
  }

  private IntegrityTokenResponse token;
  StandardIntegrityTokenProvider provider;

  private <T> void integrity(Task<T> task, Then<T> next) {
    result = null;
    task.addOnSuccessListener(next::then).addOnFailureListener(e -> show("integrity "
        + (e instanceof IntegrityServiceException c ? c.getErrorCode() : e instanceof StandardIntegrityException s ? s.getErrorCode() : e)));
  }

  void classicToken(String nonce) {
    integrity(IntegrityManagerFactory.create(this).requestIntegrityToken(IntegrityTokenRequest.builder().setNonce(nonce).build()), t -> {
      token = t;
      show("token " + t.token());
    });
  }

  /** The screen that puts right what the token says. */
  @SuppressWarnings("deprecation")
  void putRight(int type) {
    integrity(token.showDialog(this, type), code -> show("dialog " + code));
  }

  void prepareStandard(long project) {
    integrity(IntegrityManagerFactory.createStandard(this).prepareIntegrityToken(
        PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(project).build()), p -> {
          provider = p;
          show("prepared");
        });
  }

  void standardToken(String hash) {
    integrity(provider.request(StandardIntegrityTokenRequest.builder().setRequestHash(hash).build()), t -> show("token " + t.token()));
  }
}
