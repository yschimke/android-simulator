package ee.schimke.composeai.simulator.apksim.play.store;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the app sells and what its user has bought. The products come from {@code -Dapksim.play.products=FILE} (a JSON
 * array, see {@link Product#of}) and the {@code billing} command; with neither, whatever the app asks for is sold. The
 * purchases are kept with the app's data.
 */
final class Billing {
  static final int OK = 0;
  static final int USER_CANCELED = 1;
  static final int BILLING_UNAVAILABLE = 3;
  static final int DEVELOPER_ERROR = 5;
  static final int ERROR = 6;
  static final int ITEM_ALREADY_OWNED = 7;
  static final int ITEM_NOT_OWNED = 8;

  private static final String BUY = "ee.schimke.composeai.simulator.play.BUY";
  private static final String PENDING = "pending";
  /** How the purchase screen ends: by a tap, or without being shown. */
  private static final Set<String> ENDINGS = Set.of("ask", "buy", PENDING, "cancel", "decline");
  private static final String USAGE = "usage: billing | billing product {JSON} | billing grant ID [inapp|subs] | billing complete ID | "
      + "billing revoke ID | billing purchase ask|buy|pending|cancel|decline | billing available on|off";
  private static final int PURCHASED = 0;
  private static final int WAITING = 4;  // of a purchase's JSON: the client's PENDING

  private final Application app;
  private final Map<String, Product> products = new LinkedHashMap<>();
  private final Map<String, String> asked = new HashMap<>();  // the type the app looked an undescribed id up with
  private boolean anything = true;  // sold, until a product is described
  private String ending = PlayServices.context().testRun() ? "buy" : "ask";
  private boolean available = true;

  Billing(Application app) {
    this.app = app;
    String file = System.getProperty("apksim.play.products");
    if (file == null) return;
    anything = false;  // also for a file that can't be read: a typo must not sell everything
    try {
      JSONArray all = new JSONArray(Files.readString(Path.of(file)));
      for (int i = 0; i < all.length(); i++) sell(Product.of(all.getJSONObject(i)));
    } catch (IOException | JSONException e) {
      System.err.println("[apksim] apksim.play.products: " + e);
    }
  }

  private void sell(Product p) {
    products.put(p.id(), p);
    anything = false;
  }

  synchronized int status() {
    return available ? OK : BILLING_UNAVAILABLE;
  }

  /** The product of an id and type, null when it is not sold. */
  synchronized Product product(String id, String type) throws JSONException {
    Product p = products.get(id);
    if (p == null && anything) {
      asked.put(id, type);
      return Product.madeUp(id, type);
    }
    return p == null || !p.type().equals(type) ? null : p;
  }

  // Purchases: each is what the client reads, with the type beside it.

  private SharedPreferences store() {
    return app.getSharedPreferences("apksim.play", 0);
  }

  synchronized List<JSONObject> purchases(String type) throws JSONException {
    List<JSONObject> out = new ArrayList<>();
    JSONArray all = new JSONArray(store().getString("purchases", "[]"));
    for (int i = 0; i < all.length(); i++) {
      JSONObject p = all.getJSONObject(i);
      if (type == null || type.equals(p.getString("type"))) out.add(p);
    }
    return out;
  }

  private void keep(List<JSONObject> all) {
    store().edit().putString("purchases", new JSONArray(all).toString()).apply();
  }

  private static boolean of(JSONObject purchase, String id) {
    JSONArray ids = purchase.optJSONArray("productIds");
    for (int i = 0; i < ids.length(); i++) if (id.equals(ids.optString(i))) return true;
    return false;
  }

  private static boolean paid(JSONObject purchase) {
    return purchase.optInt("purchaseState") == PURCHASED;
  }

  private static void pay(JSONObject purchase, List<JSONObject> all) throws JSONException {
    String replaced = purchase.optString("replaces");
    if (!replaced.isEmpty()) all.removeIf(old -> replaced.equals(old.optString("purchaseToken")));
    long n = UUID.randomUUID().getLeastSignificantBits() >>> 1;
    purchase.put("purchaseState", PURCHASED).put("orderId", String.format("GPA.%04d-%04d-%04d-%05d",
        n % 10_000, n / 10_000 % 10_000, n / 100_000_000 % 10_000, n / 1_000_000_000_000L % 100_000));
    if (purchase.getString("type").equals(Product.SUBSCRIPTION)) purchase.put("autoRenewing", true);
  }

  /** A new purchase. One that replaces another takes its place once it is paid. */
  private synchronized JSONObject purchase(List<String> ids, String type, boolean paid, Bundle flow) throws JSONException {
    JSONObject p = new JSONObject().put("type", type).put("packageName", app.getPackageName()).put("productId", ids.get(0))
        .put("productIds", new JSONArray(ids)).put("purchaseTime", System.currentTimeMillis()).put("purchaseState", WAITING)
        .put("purchaseToken", "apksim-" + UUID.randomUUID()).put("quantity", 1).put("acknowledged", false);
    if (flow != null) {
      p.put("obfuscatedAccountId", flow.getString("accountId")).put("obfuscatedProfileId", flow.getString("obfuscatedProfileId"));
      p.put("replaces", flow.getString("oldSkuPurchaseToken"));
    }
    List<JSONObject> all = purchases(null);
    all.add(p);
    if (paid) pay(p, all);
    keep(all);
    return p;
  }

  synchronized int consume(String token) throws JSONException {
    if (!available) return BILLING_UNAVAILABLE;
    List<JSONObject> all = purchases(null);
    for (JSONObject p : all) {
      if (!p.getString("purchaseToken").equals(token)) continue;
      if (!paid(p) || !p.getString("type").equals(Product.ONCE)) return DEVELOPER_ERROR;
      all.remove(p);
      keep(all);
      return OK;
    }
    return ITEM_NOT_OWNED;
  }

  synchronized int acknowledge(String token) throws JSONException {
    if (!available) return BILLING_UNAVAILABLE;
    List<JSONObject> all = purchases(null);
    for (JSONObject p : all) {
      if (!p.getString("purchaseToken").equals(token)) continue;
      if (!paid(p)) return DEVELOPER_ERROR;
      p.put("acknowledged", true);
      keep(all);
      return OK;
    }
    return ITEM_NOT_OWNED;
  }

  // Buying

  /** The answer to the client's wish to buy: the screen to start, or why there is none. */
  synchronized Bundle buying(List<String> ids, String type, Bundle flow) throws JSONException {
    int code = status();
    for (String id : ids) {
      if (code == OK && product(id, type) == null) code = DEVELOPER_ERROR;
      for (JSONObject p : purchases(null)) {
        if (code == OK && of(p, id) && !p.getString("purchaseToken").equals(flow.getString("oldSkuPurchaseToken"))) code = ITEM_ALREADY_OWNED;
      }
    }
    Bundle out = new Bundle();
    out.putInt("RESPONSE_CODE", code);
    if (code != OK) return out;
    Intent screen = new Intent(BUY).setPackage(GmsPackages.PLAY_STORE).putStringArrayListExtra("ids", new ArrayList<>(ids))
        .putExtra("type", type).putExtra("flow", flow);
    out.putParcelable("BUY_INTENT", PendingIntent.getActivity(app, UUID.randomUUID().hashCode(), screen, PendingIntent.FLAG_IMMUTABLE));
    return out;
  }

  /** The screen itself: a plain dialog over the app, or its ending without one. */
  boolean start(Activity over, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!BUY.equals(intent.getAction()) || !GmsPackages.PLAY_STORE.equals(intent.getPackage())) return false;
    List<String> ids = intent.getStringArrayListExtra("ids");
    String type = intent.getStringExtra("type");
    String how = ending;
    if (!how.equals("ask") || over == null) {
      end(how.equals("ask") ? "cancel" : how, ids, type, intent.getBundleExtra("flow"), answer);
      return true;
    }
    StringBuilder what = new StringBuilder();
    try {
      for (String id : ids) {
        Product p = product(id, type);
        if (p == null) continue;
        what.append(p.title()).append("\n").append(p.price()).append(p.period() == null ? "" : " every " + p.period())
            .append(p.trial() == null ? "" : ", free for " + p.trial()).append("\n");
      }
    } catch (JSONException e) {
      throw new AssertionError(e);
    }
    what.append("\nNothing is paid.");
    Sheet.<String>show(over, (sheet, done) -> sheet.setTitle("Play Store (made up)").setMessage(what.toString())
        .setPositiveButton("Buy", (d, w) -> done.accept("buy"))
        .setNeutralButton("Pay later", (d, w) -> done.accept(PENDING))
        .setNegativeButton(android.R.string.cancel, (d, w) -> done.accept(null)),
        tapped -> end(tapped == null ? "cancel" : tapped, ids, type, intent.getBundleExtra("flow"), answer));
    return true;
  }

  private void end(String how, List<String> ids, String type, Bundle flow, ActivityResultHandler.ResultCallback answer) {
    boolean bought = how.equals("buy") || how.equals(PENDING);
    Intent out = new Intent();
    try {
      if (bought) withPurchase(out, purchase(ids, type, how.equals("buy"), flow));
      else out.putExtra("RESPONSE_CODE", how.equals("cancel") ? USER_CANCELED : ERROR);
    } catch (JSONException e) {
      throw new AssertionError(e);
    }
    answer.deliver(bought ? Activity.RESULT_OK : Activity.RESULT_CANCELED, out);
  }

  private static void withPurchase(Intent to, JSONObject purchase) {
    to.putExtra("RESPONSE_CODE", OK).putExtra("INAPP_PURCHASE_DATA", purchase.toString())
        .putExtra("INAPP_DATA_SIGNATURE", signature(purchase));
  }

  /** In a real one's form; an app that verifies it with its key refuses it. */
  static String signature(JSONObject purchase) {
    return java.util.Base64.getEncoder().encodeToString(purchase.optString("purchaseToken").getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  // The `billing` command: what happens away from the app

  synchronized String command(String[] a) {
    String what = a.length > 1 ? a[1] : "";
    String rest = a.length < 3 ? "" : String.join(" ", java.util.Arrays.copyOfRange(a, 2, a.length));
    try {
      switch (what) {
        case "" -> {
          return describe();
        }
        case "product" -> sell(Product.of(new JSONObject(rest)));
        case "grant" -> {
          if (a.length < 3 || a.length > 4) return USAGE;
          String id = a[2];
          String type = a.length == 4 ? a[3] : products.containsKey(id) ? products.get(id).type() : asked.getOrDefault(id, Product.ONCE);
          if (!type.equals(Product.ONCE) && !type.equals(Product.SUBSCRIPTION)) return USAGE;
          if (product(id, type) == null) return "error: no " + type + " product " + id;
          if (purchases(null).stream().anyMatch(p -> of(p, id))) return "error: " + id + " is already bought";
          tell(purchase(List.of(id), type, true, null));
        }
        case "complete", "revoke" -> {
          List<JSONObject> all = purchases(null);
          JSONObject p = all.stream().filter(x -> of(x, rest)).findFirst().orElse(null);
          if (p == null) return "error: no purchase of " + rest;
          if (what.equals("revoke")) {
            all.remove(p);
          } else {
            if (paid(p)) return "error: " + rest + " is already paid";
            pay(p, all);
          }
          keep(all);
          if (what.equals("complete")) tell(p);
        }
        case "purchase" -> {
          if (!ENDINGS.contains(rest)) return USAGE;
          ending = rest;
        }
        case "available" -> {
          if (!rest.equals("on") && !rest.equals("off")) return USAGE;
          available = rest.equals("on");
        }
        default -> {
          return USAGE;
        }
      }
      return "ok";
    } catch (JSONException e) {
      return "error: " + e.getMessage();
    }
  }

  private String describe() throws JSONException {
    List<String> sold = new ArrayList<>();
    for (Product p : products.values()) sold.add(p.id() + " " + p.price());
    List<String> bought = new ArrayList<>();
    for (JSONObject p : purchases(null)) {
      bought.add(p.getJSONArray("productIds").join(",").replace("\"", "")
          + (!paid(p) ? " pending" : p.getBoolean("acknowledged") ? " acknowledged" : " not acknowledged"));
    }
    return "available=" + (available ? "on" : "off") + " purchase=" + ending + " products=" + (anything ? "any" : sold) + " purchases=" + bought;
  }

  /** A purchase made or paid while the app runs: its listener hears of it. */
  private void tell(JSONObject purchase) {
    Intent updated = new Intent("com.android.vending.billing.PURCHASES_UPDATED").setPackage(app.getPackageName());
    withPurchase(updated, purchase);
    app.sendBroadcast(updated);
  }
}
