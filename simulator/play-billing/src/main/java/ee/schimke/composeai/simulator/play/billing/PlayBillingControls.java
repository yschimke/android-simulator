package ee.schimke.composeai.simulator.play.billing;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Play Billing control panel, over the {@code billing} command: whether billing works, what
 * the next purchase does, and the catalog and purchases the app sees.
 */
final class PlayBillingControls extends CommandControlPanel {
  private final PlayBillingService service;

  PlayBillingControls(PlayBillingService service) {
    super(PlayBillingControlsSpec.SPEC);
    this.service = service;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return service.describe();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    service.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    JSONArray products = described.optJSONArray("products");
    JSONArray purchases = described.optJSONArray("purchases");
    int productCount = products == null ? 0 : products.length();
    StringBuilder ids = new StringBuilder();
    for (int i = 0; i < productCount; i++) {
      if (i > 0) ids.append(", ");
      ids.append(products.getJSONObject(i).optString("productId"));
    }
    int pending = 0;
    int acknowledged = 0;
    int purchaseCount = purchases == null ? 0 : purchases.length();
    for (int i = 0; i < purchaseCount; i++) {
      JSONObject purchase = purchases.getJSONObject(i);
      if (purchase.optInt("purchaseState") != PlayBillingService.PURCHASE_STATE_PURCHASED) {
        pending++;
      } else if (purchase.optBoolean("acknowledged")) {
        acknowledged++;
      }
    }
    String productText = productCount == 0 ? "none" : productCount + ": " + ids;
    if (productText.length() > 80) productText = productText.substring(0, 77) + "...";
    return new JSONObject()
        .put("outcome", described.optString("purchaseOutcome", "ok"))
        .put("products", productText)
        .put(
            "purchases",
            purchaseCount + " (" + pending + " pending, " + acknowledged + " acknowledged)");
  }

  @Override
  public boolean isActive() {
    return service.inUse();
  }
}
