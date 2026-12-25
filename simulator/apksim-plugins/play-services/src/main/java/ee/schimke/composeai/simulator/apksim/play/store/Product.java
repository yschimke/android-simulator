package ee.schimke.composeai.simulator.apksim.play.store;

import java.math.BigDecimal;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One thing the app sells. {@code period} is null for one that is bought once; {@code trial} is a free time before the first payment. */
record Product(String id, String title, String description, String price, long micros, String currency, String period, String trial) {
  static final String ONCE = "inapp";
  static final String SUBSCRIPTION = "subs";

  /** {"id":"pro","type":"subs","title":"Pro","price":"$4.99","currency":"USD","period":"P1M","trial":"P7D"}: all but the id may be left out. */
  static Product of(JSONObject o) throws JSONException {
    String id = o.getString("id");
    boolean subscription = o.optString("type", o.has("period") ? SUBSCRIPTION : ONCE).equals(SUBSCRIPTION);
    String price = o.optString("price", subscription ? "$4.99" : "$1.99");
    return new Product(id, o.optString("title", id), o.optString("description", id), price,
        o.has("micros") ? o.getLong("micros") : micros(price), o.optString("currency", "USD"),
        subscription ? o.optString("period", "P1M") : null, subscription && o.has("trial") ? o.getString("trial") : null);
  }

  /** What is sold under an id nobody described. */
  static Product madeUp(String id, String type) throws JSONException {
    return of(new JSONObject().put("id", id).put("type", type));
  }

  private static long micros(String price) throws JSONException {
    try {
      // "1,200.00" is clear, "4,99" and "1,200" are not.
      if (price.contains(",") && !price.contains(".")) throw new NumberFormatException(price);
      return new BigDecimal(price.replaceAll("[^0-9.]", "")).movePointRight(6).longValueExact();
    } catch (ArithmeticException | NumberFormatException e) {
      throw new JSONException("no amount in the price \"" + price + "\": give it as \"micros\"");
    }
  }

  String type() {
    return period == null ? ONCE : SUBSCRIPTION;
  }

  /** What ProductDetails is made from (billing 5 and later). */
  JSONObject details() throws JSONException {
    JSONObject out = new JSONObject().put("productId", id).put("type", type()).put("title", title).put("name", title)
        .put("description", description).put("skuDetailsToken", "apksim-" + id);
    if (period == null) {
      JSONObject offer = price(new JSONObject(), price, micros).put("offerIdToken", "apksim-" + id);
      return out.put("oneTimePurchaseOfferDetails", offer).put("oneTimePurchaseOfferDetailsList", new JSONArray().put(offer));
    }
    JSONArray offers = new JSONArray();
    JSONObject paid = price(new JSONObject(), price, micros).put("billingPeriod", period).put("recurrenceMode", 1);
    if (trial != null) {
      JSONObject free = price(new JSONObject(), "Free", 0).put("billingPeriod", trial).put("billingCycleCount", 1).put("recurrenceMode", 2);
      offers.put(offer("-trial", new JSONArray().put(free).put(paid)).put("offerId", "trial"));
    }
    return out.put("subscriptionOfferDetails", offers.put(offer("", new JSONArray().put(paid))));
  }

  private JSONObject offer(String token, JSONArray phases) throws JSONException {
    return new JSONObject().put("basePlanId", "base").put("offerIdToken", "apksim-" + id + token)
        .put("offerTags", new JSONArray()).put("pricingPhases", phases);
  }

  private JSONObject price(JSONObject to, String formatted, long amount) throws JSONException {
    return to.put("formattedPrice", formatted).put("priceAmountMicros", amount).put("priceCurrencyCode", currency);
  }

  /** What SkuDetails is made from (billing 4 and earlier). */
  JSONObject sku() throws JSONException {
    return new JSONObject().put("productId", id).put("type", type()).put("title", title).put("name", title)
        .put("description", description).put("price", price).put("price_amount_micros", micros)
        .put("price_currency_code", currency).put("skuDetailsToken", "apksim-" + id)
        .put("subscriptionPeriod", period).put("freeTrialPeriod", trial);
  }
}
