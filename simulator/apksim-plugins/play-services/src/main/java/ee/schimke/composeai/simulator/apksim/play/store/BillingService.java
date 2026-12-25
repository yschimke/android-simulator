package ee.schimke.composeai.simulator.apksim.play.store;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** The Play Store's IInAppBillingService. Call numbers and the names in the Bundles are the client's. */
final class BillingService extends GmsBinder {
  /**
   * The newest version of the calls that is answered (billing 8's product queries). A client that knows a newer one asks
   * for it first, is told it is not there, and does without what came with it.
   */
  private static final int NEWEST = 20;
  private static final String CONFIG = "com.android.vending.billing.IInAppBillingGetBillingConfigCallback";
  private static final int NOT_FOUND = 3;  // UnfetchedProduct.StatusCode

  BillingService() {
    super("com.android.vending.billing.IInAppBillingService", List.of());
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
    Billing billing = PlayStore.billing();
    int version = data.readInt();
    data.readString();  // the app's package
    try {
      switch (code) {
        case 1, 10 -> {  // isBillingSupported
          reply.writeNoException();
          reply.writeInt(version > NEWEST ? Billing.BILLING_UNAVAILABLE : billing.status());
        }
        case 2, 901 -> {  // getSkuDetails, and with extra parameters
          String type = data.readString();
          Bundle asked = bundle(data);
          Bundle extra = code == 901 ? bundle(data) : null;
          answer(reply, details(billing, type, asked.getStringArrayList("ITEM_ID_LIST"),
              extra != null && "PRODUCT_DETAILS".equals(extra.getString("SKU_DETAILS_RESPONSE_FORMAT"))));
        }
        case 3, 8 -> {  // getBuyIntent
          List<String> ids = new ArrayList<>(List.of(data.readString()));
          String type = data.readString();
          data.readString();  // the developer's payload, which the client no longer sends
          Bundle flow = code == 8 ? bundle(data) : new Bundle();
          List<String> more = flow.getStringArrayList("additionalSkus");
          if (more != null) ids.addAll(more);
          answer(reply, billing.buying(ids, type, flow));
        }
        case 4, 11 -> {  // getPurchases
          String type = data.readString();
          answer(reply, purchases(billing, type));
        }
        case 5 -> {
          int result = billing.consume(data.readString());
          reply.writeNoException();
          reply.writeInt(result);
        }
        case 12 -> answer(reply, code(billing.consume(data.readString())));
        case 902 -> answer(reply, code(billing.acknowledge(data.readString())));
        case 9 -> {  // getPurchaseHistory: billing 7 and earlier
          String type = data.readString();
          answer(reply, purchases(billing, type));
        }
        case 1301 -> {  // getBillingConfig
          bundle(data);
          IBinder callback = data.readStrongBinder();
          Bundle config = code(billing.status());
          config.putString("BILLING_CONFIG", new JSONObject().put("countryCode", "US").toString());
          send(callback, CONFIG, 1, p -> {
            p.writeInt(1);
            config.writeToParcel(p, 0);
          });
          reply.writeNoException();
        }
        default -> {
          return false;
        }
      }
    } catch (JSONException e) {
      answer(reply, code(Billing.ERROR));
    }
    return true;
  }

  private static Bundle code(int response) {
    Bundle out = new Bundle();
    out.putInt("RESPONSE_CODE", response);
    out.putString("DEBUG_MESSAGE", "");
    return out;
  }

  private static Bundle details(Billing billing, String type, List<String> ids, boolean modern) throws JSONException {
    Bundle out = code(billing.status());
    if (billing.status() != Billing.OK) return out;  // the client looks at a list first
    ArrayList<String> found = new ArrayList<>();
    ArrayList<String> missing = new ArrayList<>();
    for (String id : ids) {
      Product p = billing.product(id, type);
      if (p != null) found.add((modern ? p.details() : p.sku()).toString());
      else missing.add(new JSONObject().put("productId", id).put("type", type).put("statusCode", NOT_FOUND).toString());
    }
    out.putStringArrayList("DETAILS_LIST", found);
    if (modern) out.putStringArrayList("UNFETCHED_PRODUCT_LIST", missing);
    return out;
  }

  private static Bundle purchases(Billing billing, String type) throws JSONException {
    Bundle out = code(billing.status());
    if (billing.status() != Billing.OK) return out;
    ArrayList<String> ids = new ArrayList<>();
    ArrayList<String> data = new ArrayList<>();
    ArrayList<String> signatures = new ArrayList<>();
    for (JSONObject p : billing.purchases(type)) {
      ids.add(p.getString("productId"));
      data.add(p.toString());
      signatures.add(Billing.signature(p));
    }
    out.putStringArrayList("INAPP_PURCHASE_ITEM_LIST", ids);
    out.putStringArrayList("INAPP_PURCHASE_DATA_LIST", data);
    out.putStringArrayList("INAPP_DATA_SIGNATURE_LIST", signatures);
    return out;
  }

  static Bundle bundle(Parcel data) {
    return data.readInt() == 0 ? new Bundle() : Bundle.CREATOR.createFromParcel(data);
  }

  private static void answer(Parcel reply, Bundle out) {
    reply.writeNoException();
    reply.writeInt(1);
    out.writeToParcel(reply, 0);
  }
}
