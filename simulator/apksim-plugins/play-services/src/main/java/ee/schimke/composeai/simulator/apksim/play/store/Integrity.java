package ee.schimke.composeai.simulator.apksim.play.store;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Base64;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Play Integrity, the classic and the standard requests, with tokens that vouch for nothing: they are not encrypted or
 * signed, and say themselves that they are a test's. Google does not decode them, so a server that asks it refuses the
 * app. A test's own server can read them: {@link #PREFIX}, then the verdict as Google's decoder returns it, in base64url.
 */
final class Integrity {
  private static final String PROTOCOL = "com.google.android.play.core.integrity.protocol.";
  private static final String INTEGRITY = "ee.schimke.composeai.simulator.play.INTEGRITY";
  private static final String PREFIX = "apksim-test-integrity.";
  private static final String USAGE = "usage: integrity | integrity device none|virtual|basic|device|strong | "
      + "integrity app recognized|unrecognized|unevaluated | integrity license licensed|unlicensed|unevaluated | "
      + "integrity fail ERROR_NAME [remediable] | integrity ok | integrity expire | integrity dialog ask|accept|cancel";

  private static final String CLASSIC_ONLY = "PLAY_STORE_ACCOUNT_NOT_FOUND";
  /** Those of IntegrityErrorCode and StandardIntegrityErrorCode that a request does not bring about itself. */
  private static final Map<String, Integer> ERRORS = Map.ofEntries(Map.entry("API_NOT_AVAILABLE", -1),
      Map.entry("PLAY_STORE_NOT_FOUND", -2), Map.entry("NETWORK_ERROR", -3), Map.entry(CLASSIC_ONLY, -4),
      Map.entry("APP_NOT_INSTALLED", -5), Map.entry("PLAY_SERVICES_NOT_FOUND", -6), Map.entry("APP_UID_MISMATCH", -7),
      Map.entry("TOO_MANY_REQUESTS", -8), Map.entry("CANNOT_BIND_TO_SERVICE", -9),
      Map.entry("GOOGLE_SERVER_UNAVAILABLE", -12), Map.entry("PLAY_STORE_VERSION_OUTDATED", -14),
      Map.entry("PLAY_SERVICES_VERSION_OUTDATED", -15), Map.entry("CLOUD_PROJECT_NUMBER_IS_INVALID", -16),
      Map.entry("INTERNAL_ERROR", -100));
  private static final String TRANSIENT = "CLIENT_TRANSIENT_ERROR";  // -17, and -18 of a standard request
  private static final int NONCE_TOO_SHORT = -10;
  private static final int NONCE_TOO_LONG = -11;
  private static final int CLOUD_PROJECT_NUMBER_IS_INVALID = -16;
  private static final int REQUEST_HASH_TOO_LONG = -17;
  private static final int TOKEN_PROVIDER_INVALID = -19;

  // IntegrityDialogTypeCode
  private static final int GET_LICENSED = 1;
  private static final int GET_INTEGRITY = 4;
  private static final int GET_STRONG_INTEGRITY = 5;

  private static final List<String> DEVICE = List.of("none", "virtual", "basic", "device", "strong");
  private static final Map<String, String> APP = Map.of("recognized", "PLAY_RECOGNIZED", "unrecognized",
      "UNRECOGNIZED_VERSION", "unevaluated", "UNEVALUATED");

  private final Application app;
  private final Set<Long> providers = new HashSet<>();  // the token providers that are still good
  private long nextProvider = System.currentTimeMillis();
  private String device = "virtual";
  private String recognized = "unrecognized";
  private String license = "unevaluated";
  private String failure;  // null when there is none
  private boolean remediable;
  private String dialog = "ask";
  private int prepared;
  private int classic;
  private int standard;

  Integrity(Application app) {
    this.app = app;
  }

  /** IIntegrityService: calls are one way, and answered through a callback. */
  static final class Classic extends GmsBinder {
    Classic() {
      super(PROTOCOL + "IIntegrityService", List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 2 && code != 3) return false;
      Bundle request = BillingService.bundle(data);
      IBinder callback = data.readStrongBinder();
      Integrity now = PlayStore.integrity();
      if (code == 2) tell(callback, "IIntegrityServiceCallback", 2, now.token(request));
      else tell(callback, "IRequestDialogCallback", 2, now.dialog(request));
      return true;
    }
  }

  /** IExpressIntegrityService: a token provider is prepared first, and asked for each token. */
  static final class Standard extends GmsBinder {
    Standard() {
      super(PROTOCOL + "IExpressIntegrityService", List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 2 && code != 3 && code != 6) return false;
      Bundle request = BillingService.bundle(data);
      IBinder callback = data.readStrongBinder();
      Integrity now = PlayStore.integrity();
      switch (code) {
        case 2 -> tell(callback, "IExpressIntegrityServiceCallback", 2, now.prepare(request));
        case 3 -> tell(callback, "IExpressIntegrityServiceCallback", 3, now.expressToken(request));
        default -> tell(callback, "IRequestDialogCallback", 2, now.dialog(request));
      }
      return true;
    }
  }

  private static void tell(IBinder callback, String name, int code, Bundle answer) {
    GmsBinder.send(callback, PROTOCOL + name, code, p -> {
      p.writeInt(1);
      answer.writeToParcel(p, 0);
    });
  }

  private synchronized Bundle token(Bundle request) {
    classic++;
    if (failure != null) return failed(false);
    byte[] nonce = request.getByteArray("nonce");
    if (nonce == null || nonce.length < 16) return error(NONCE_TOO_SHORT);
    if (nonce.length > 500) return error(NONCE_TOO_LONG);
    return answer("nonce", Base64.encodeToString(nonce, Base64.URL_SAFE | Base64.NO_WRAP));
  }

  private synchronized Bundle prepare(Bundle request) {
    prepared++;
    if (failsStandard()) return failed(true);
    if (request.getLong("cloud.prj") <= 0) return error(CLOUD_PROJECT_NUMBER_IS_INVALID);
    providers.add(++nextProvider);
    Bundle out = new Bundle();
    out.putLong("warm.up.sid", nextProvider);
    return out;
  }

  private synchronized Bundle expressToken(Bundle request) {
    standard++;
    if (failsStandard()) return failed(true);
    if (!providers.contains(request.getLong("warm.up.sid"))) return error(TOKEN_PROVIDER_INVALID);
    String hash = request.getString("nonce");
    if (hash != null && hash.getBytes(StandardCharsets.UTF_8).length > 500) return error(REQUEST_HASH_TOO_LONG);
    return answer("requestHash", hash);
  }

  /** Whether the failure is one that a standard request can have. */
  private boolean failsStandard() {
    return failure != null && !failure.equals(CLASSIC_ONLY);
  }

  private static Bundle error(int code) {
    Bundle out = new Bundle();
    out.putInt("error", code);
    return out;
  }

  private Bundle failed(boolean ofStandard) {
    Bundle out = error(failure.equals(TRANSIENT) ? ofStandard ? -18 : -17 : ERRORS.get(failure));
    out.putBoolean("is.error.remediable", remediable);
    return out;
  }

  private Bundle answer(String asked, String value) {
    Bundle out = new Bundle();
    out.putString("token", PREFIX + url(verdict(asked, value).getBytes(StandardCharsets.UTF_8)));
    out.putLong("request.token.sid", classic + standard);
    return out;
  }

  /** The tokenPayloadExternal of Google's decoder. */
  private String verdict(String asked, String value) {
    try {
      JSONObject request = new JSONObject().put("requestPackageName", app.getPackageName()).putOpt(asked, value)
          .put("timestampMillis", Long.toString(System.currentTimeMillis()));
      JSONObject itself = new JSONObject().put("appRecognitionVerdict", APP.get(recognized));
      if (!recognized.equals("unevaluated")) {
        PackageInfo p = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        JSONArray certificates = new JSONArray();
        if (p.signingInfo != null) for (Signature s : p.signingInfo.getApkContentsSigners()) certificates.put(sha256(s.toByteArray()));
        itself.put("packageName", app.getPackageName()).put("certificateSha256Digest", certificates)
            .put("versionCode", Long.toString(p.getLongVersionCode()));
      }
      JSONArray meets = new JSONArray();
      int level = DEVICE.indexOf(device);
      if (level == 1) meets.put("MEETS_VIRTUAL_INTEGRITY");
      for (int i = 2; i <= level; i++) meets.put("MEETS_" + DEVICE.get(i).toUpperCase(Locale.ROOT) + "_INTEGRITY");
      return new JSONObject().put("requestDetails", request).put("appIntegrity", itself)
          .put("deviceIntegrity", new JSONObject().put("deviceRecognitionVerdict", meets))
          .put("accountDetails", new JSONObject().put("appLicensingVerdict", license.toUpperCase(Locale.ROOT)))
          .put("testingDetails", new JSONObject().put("isTestingResponse", true)).toString();
    } catch (JSONException | PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String sha256(byte[] certificate) {
    try {
      return url(MessageDigest.getInstance("SHA-256").digest(certificate));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String url(byte[] bytes) {
    return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
  }

  /**
   * The screen that puts right what the verdict says. Without one the client says it is unavailable: in a test run, which
   * only records the client's start of its screen for a result, the app would wait for ever.
   */
  private synchronized Bundle dialog(Bundle request) {
    int type = request.getInt("dialog.intent.type");
    Bundle out = new Bundle();
    // The others are about apps that capture the screen or control the device: there are none.
    if (!PlayServices.context().testRun() && (type == GET_LICENSED || type == GET_INTEGRITY || type == GET_STRONG_INTEGRITY)) {
      out.putParcelable("dialog.intent", PendingIntent.getActivity(app, type,
          new Intent(INTEGRITY).setPackage(GmsPackages.PLAY_STORE).putExtra("type", type), PendingIntent.FLAG_IMMUTABLE));
    }
    return out;
  }

  boolean start(Activity over, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!INTEGRITY.equals(intent.getAction()) || !GmsPackages.PLAY_STORE.equals(intent.getPackage())) return false;
    int type = intent.getIntExtra("type", 0);
    if (!dialog.equals("ask")) {
      end(type, dialog.equals("accept"), answer);
      return true;
    }
    String what = type == GET_LICENSED ? "Get this app from the Play Store." : "Fix a problem with this device.";
    Sheet.<Boolean>show(over, (sheet, done) -> sheet.setTitle("Play Store (made up)").setMessage(what + "\n\nNothing is sent.")
        .setPositiveButton("Fix", (d, w) -> done.accept(true))
        .setNegativeButton("Not now", (d, w) -> done.accept(null)),
        tapped -> end(type, tapped != null, answer));
    return true;
  }

  private void end(int type, boolean right, ActivityResultHandler.ResultCallback answer) {
    if (right) {
      synchronized (this) {
        license = "licensed";
        recognized = "recognized";
        if (type != GET_LICENSED) {
          failure = null;
          if (type == GET_STRONG_INTEGRITY) device = "strong";
          else if (DEVICE.indexOf(device) < DEVICE.indexOf("device")) device = "device";
        }
      }
    }
    answer.deliver(right ? Activity.RESULT_OK : Activity.RESULT_CANCELED, new Intent());
  }

  // The `integrity` command

  synchronized String command(String[] a) {
    String what = a.length > 1 ? a[1] : "";
    String value = a.length > 2 ? a[2] : "";
    if (a.length > (what.equals("fail") ? 4 : 3)) return USAGE;
    boolean known = switch (what) {
      case "device" -> DEVICE.contains(value);
      case "app" -> APP.containsKey(value);
      case "license" -> Set.of("licensed", "unlicensed", "unevaluated").contains(value);
      case "dialog" -> Set.of("ask", "accept", "cancel").contains(value);
      case "fail" -> !value.isEmpty() && (a.length == 3 || a[3].equals("remediable"));
      case "", "ok", "expire" -> a.length <= 2;
      default -> false;
    };
    if (!known) return USAGE;
    switch (what) {
      case "device" -> device = value;
      case "app" -> recognized = value;
      case "license" -> license = value;
      case "dialog" -> dialog = value;
      case "fail" -> {
        String name = value.toUpperCase(Locale.ROOT).replace('-', '_');
        if (!ERRORS.containsKey(name) && !name.equals(TRANSIENT)) {
          return "error: no such error: " + value + "; there are " + TRANSIENT + ", " + String.join(", ", new java.util.TreeSet<>(ERRORS.keySet()));
        }
        failure = name;
        remediable = a.length == 4;
      }
      case "ok" -> failure = null;
      case "expire" -> providers.clear();
      default -> {
        return "device=" + device + " app=" + recognized + " license=" + license + " fail=" + (failure == null ? "none" : failure)
            + " dialog=" + dialog + " prepared=" + prepared + " classic=" + classic + " standard=" + standard;
      }
    }
    return "ok";
  }
}
