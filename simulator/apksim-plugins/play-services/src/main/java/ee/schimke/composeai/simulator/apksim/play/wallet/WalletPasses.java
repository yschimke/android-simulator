package ee.schimke.composeai.simulator.apksim.play.wallet;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Base64;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** {@code IThirdPartyPayService}, the service behind {@code PayClient}: whether passes can be saved, and saving them. */
final class WalletPasses extends GmsBinder {
  private static final String CALLBACKS = "com.google.android.gms.pay.internal.IPayServiceCallbacks";
  private static final int TX_AVAILABILITY = 2;
  private static final int TX_SAVE = 3;
  private static final int CB_PENDING_INTENT = 18;
  private static final int CB_AVAILABILITY = 20;

  private static final int NOT_ELIGIBLE = 2;
  // PayClient.SavePassesResult
  private static final int API_UNAVAILABLE = 1;
  private static final int SAVE_ERROR = 2;

  WalletPasses() {
    super("com.google.android.gms.pay.internal.IThirdPartyPayService",
        List.of("pay_get_pay_api_availability_status 3", "pay_save_passes 5", "pay_save_passes_jwt 3"));
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    if (code != TX_AVAILABILITY && code != TX_SAVE) return false;
    SafeParcels.Fields request = readArgument(data);
    String json = code == TX_SAVE ? request.string(1) : null;
    String jwt = code == TX_SAVE ? request.string(2) : null;
    IBinder callback = data.readStrongBinder();
    boolean available = Wallet.passesAvailable();
    if (code == TX_AVAILABILITY) {
      send(callback, CALLBACKS, CB_AVAILABILITY, p -> {
        p.writeInt(1);
        writeStatus(p, STATUS_SUCCESS, null, null);
        p.writeInt(available ? 0 : NOT_ELIGIBLE);
      });
    } else {
      PendingIntent screen = Wallet.screen((over, answer) -> {
        if (available) save(over, answer, json, jwt);
        else answer.deliver(API_UNAVAILABLE, new Intent());
      });
      send(callback, CALLBACKS, CB_PENDING_INTENT, p -> {
        p.writeInt(1);
        writeStatus(p, STATUS_RESOLUTION_REQUIRED, null, screen);
      });
    }
    reply.writeNoException();
    return true;
  }

  private static void save(Activity over, ActivityResultHandler.ResultCallback answer, String json, String jwt) {
    List<String> passes;
    try {
      passes = passes(new JSONObject(json != null ? json : claims(jwt)));
    } catch (JSONException | IllegalArgumentException e) {
      failed(answer, "Not passes: " + e.getMessage());
      return;
    }
    Wallet.How how = Wallet.passes();
    if (!how.ask()) {
      end(how, passes, answer);
      return;
    }
    Sheet.<Wallet.How>show(over, (sheet, done) -> sheet.setTitle("Google Wallet (made up)")
        .setMessage(String.join("\n", passes) + "\n\nNothing is sent.")
        .setPositiveButton("Add", (d, w) -> done.accept(Wallet.How.OK))
        .setNegativeButton("Cancel", (d, w) -> done.accept(null)),
        chosen -> end(chosen == null ? Wallet.How.CANCEL : chosen, passes, answer));
  }

  private static void end(Wallet.How how, List<String> passes, ActivityResultHandler.ResultCallback answer) {
    if (how.canceled()) {
      answer.deliver(Activity.RESULT_CANCELED, new Intent());
    } else if (how.error() != 0) {
      failed(answer, "A made-up error.");
    } else {
      Wallet.saved(passes);
      answer.deliver(Activity.RESULT_OK, new Intent());
    }
  }

  private static void failed(ActivityResultHandler.ResultCallback answer, String message) {
    System.err.println("[apksim] Google Wallet: " + message);
    answer.deliver(SAVE_ERROR, new Intent().putExtra("extra_api_error_message", message));
  }

  /** The claims of a signed token. The signature is not looked at. */
  private static String claims(String jwt) {
    String[] parts = jwt == null ? new String[0] : jwt.split("\\.");
    if (parts.length != 3) throw new IllegalArgumentException("a JWT has three parts");
    return new String(Base64.decode(parts[1], Base64.URL_SAFE), StandardCharsets.UTF_8);
  }

  /** The ids of the objects in it, as {@code genericObjects} ISSUER.SUFFIX. */
  private static List<String> passes(JSONObject claims) throws JSONException {
    JSONObject payload = claims.getJSONObject("payload");
    List<String> out = new ArrayList<>();
    for (Iterator<String> kinds = payload.keys(); kinds.hasNext(); ) {
      String kind = kinds.next();
      JSONArray objects = kind.endsWith("Objects") ? payload.getJSONArray(kind) : new JSONArray();
      for (int i = 0; i < objects.length(); i++) out.add(kind + " " + objects.getJSONObject(i).getString("id"));
    }
    if (out.isEmpty()) throw new JSONException("there is no object in the payload");
    return out;
  }
}
