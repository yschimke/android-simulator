package ee.schimke.composeai.simulator.apksim.play.utilities;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * SMS Retriever and SMS User Consent: an app without the SMS permission waits five minutes for one message, here from the
 * {@code sms} command. The retriever's names the app by a hash at its end; for the other the user is asked.
 */
final class SmsCodes {
  private static final String PACKAGE = "com.google.android.gms.auth.api.phone.";
  static final String CONSENT_SCREEN = PACKAGE + "ui.UserConsentPromptActivity";
  /** An app's receiver wants it of the sender. */
  static final String PERMISSION = PACKAGE + "permission.SEND";
  static final String CONSENT = PACKAGE + "ACTION_USER_CONSENT";
  private static final String MESSAGE = PACKAGE + "EXTRA_SMS_MESSAGE";
  private static final int STATUS_TIMEOUT = 15;
  private static final int STATUS_API_NOT_AVAILABLE = 36501;
  private static final long WAIT = 5 * 60 * 1000;
  /** What Play services takes for a code: 4 to 10 letters and digits, with a digit. */
  private static final Pattern CODE = Pattern.compile("\\b(?=[A-Za-z]*\\d)[A-Za-z0-9]{4,10}\\b");
  private static final String USAGE = "usage: sms | sms SENDER TEXT ({hash} in it is the app's) | sms timeout";

  private final Application app;
  private final Handler main = new Handler(Looper.getMainLooper());
  private boolean retrieving;
  private boolean consenting;
  /** Whom the consent is for, null for anyone who is not a contact. */
  private String sender;

  SmsCodes(Application app) {
    this.app = app;
  }

  static final class Service extends GmsBinder {
    private static final String CALLBACK = PACKAGE + "internal.ISmsRetrieverResultCallback";

    Service() {
      super(PACKAGE + "internal.ISmsRetrieverApiService", List.of("sms_retrieve", "user_consent 3", "sms_code_autofill", "sms_code_browser"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      SmsCodes sms = Utilities.sms();
      switch (code) {
        case 1 -> {
          sms.listen(true, null);
          started(data.readStrongBinder());
        }
        case 2 -> {
          sms.listen(false, data.readString());
          started(data.readStrongBinder());
        }
        // For the device's autofill service and default browser, which the app is not.
        case 3, 6 -> sendStatus(data.readStrongBinder(), STATUS_API_NOT_AVAILABLE, "API_NOT_AVAILABLE");
        case 4 -> unavailable(data.readStrongBinder(), "internal.IAutofillPermissionStateCallback");
        case 5 -> {
          data.readString();
          unavailable(data.readStrongBinder(), "internal.IOngoingSmsRequestCallback");
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private static void started(IBinder callback) {
      send(callback, CALLBACK, 1, p -> {
        p.writeInt(1);
        writeStatus(p, STATUS_SUCCESS, null, null);
      });
    }

    private static void unavailable(IBinder callback, String name) {
      send(callback, PACKAGE + name, 1, p -> {
        p.writeInt(1);
        writeStatus(p, STATUS_API_NOT_AVAILABLE, "API_NOT_AVAILABLE", null);
        p.writeInt(0);
      });
    }
  }

  private synchronized void listen(boolean retriever, String from) {
    if (retriever) {
      retrieving = true;
    } else {
      consenting = true;
      sender = from;
    }
    Object token = retriever ? "retriever" : "consent";
    main.removeCallbacksAndMessages(token);
    main.postDelayed(() -> timeout(retriever), token, WAIT);
  }

  void stop() {
    main.removeCallbacksAndMessages(null);
  }

  private synchronized void timeout(boolean retriever) {
    if (!(retriever ? retrieving : consenting)) return;
    over(retriever);
    tell(STATUS_TIMEOUT, new Intent());
  }

  private void over(boolean retriever) {
    if (retriever) retrieving = false;
    else consenting = false;
    main.removeCallbacksAndMessages(retriever ? "retriever" : "consent");
  }

  private void tell(int status, Intent what) {
    what.setAction(PACKAGE + "SMS_RETRIEVED").setPackage(app.getPackageName()).putExtra(PACKAGE + "EXTRA_STATUS",
        SafeParcels.clientObject(app, "com.google.android.gms.common.api.Status",
            p -> GmsBinder.writeStatus(p, status, null, null)));
    try {
      app.createPackageContext(GmsPackages.GMS, 0).sendBroadcast(what);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Which is waited for gets it: "retrieved", "consent", or why nobody does. */
  private synchronized String arrived(String from, String text) {
    if (retrieving && text.contains(hash())) {
      over(true);
      tell(GmsBinder.STATUS_SUCCESS, new Intent().putExtra(MESSAGE, text));
      return "retrieved";
    }
    if (consenting && (sender == null || sender.equals(from)) && CODE.matcher(text).find()) {
      over(false);
      Intent ask = new Intent(CONSENT).setPackage(GmsPackages.GMS)
          .setClassName(GmsPackages.GMS, CONSENT_SCREEN).putExtra(MESSAGE, text);
      tell(GmsBinder.STATUS_SUCCESS, new Intent().putExtra(PACKAGE + "EXTRA_CONSENT_INTENT", ask));
      return "consent";
    }
    if (consenting) return sender == null || sender.equals(from) ? "error: the message has no code" : "error: the app waits for " + sender;
    return retrieving ? "error: the message does not have the app's hash, " + hash() : "error: the app is not waiting for a message";
  }

  /** The app's name in a message, of its package and certificate. */
  private String hash() {
    try {
      @SuppressWarnings("deprecation")
      Signature[] signed = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
      String named = app.getPackageName() + " " + (signed == null || signed.length == 0 ? "" : signed[0].toCharsString());
      byte[] sha = MessageDigest.getInstance("SHA-256").digest(named.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder().encodeToString(sha).substring(0, 11);
    } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  boolean start(Activity over, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!CONSENT.equals(intent.getAction()) || !GmsPackages.GMS.equals(intent.getPackage())) return false;
    String text = intent.getStringExtra(MESSAGE);
    CharSequence name = app.getPackageManager().getApplicationLabel(app.getApplicationInfo());
    Sheet.<Boolean>show(over, (sheet, done) -> sheet.setTitle("Allow " + name + " to read this message?").setMessage(text)
        .setPositiveButton("Allow", (d, w) -> done.accept(true))
        .setNegativeButton("Deny", (d, w) -> done.accept(null)),
        allowed -> answer.deliver(allowed == null ? Activity.RESULT_CANCELED : Activity.RESULT_OK,
            allowed == null ? null : new Intent().putExtra(MESSAGE, text)));
    return true;
  }

  /** The {@code sms} command. */
  String command(String[] a) {
    if (a.length == 1) {
      synchronized (this) {
        return "retriever=" + retrieving + " consent=" + consenting + " hash=" + hash();
      }
    }
    if (a.length == 2 && a[1].equals("timeout")) {
      synchronized (this) {
        if (!retrieving && !consenting) return "error: the app is not waiting for a message";
        timeout(true);
        timeout(false);
      }
      return "ok";
    }
    if (a.length < 3) return USAGE;
    String to = arrived(a[1], Utilities.rest(a, 2).replace("{hash}", hash()));
    return to.startsWith("error") ? to : to;
  }
}
