package ee.schimke.composeai.samples.play.utilities;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.android.installreferrer.api.InstallReferrerClient;
import com.android.installreferrer.api.InstallReferrerStateListener;
import com.google.android.gms.ads.identifier.AdvertisingIdClient;
import com.google.android.gms.appset.AppSet;
import com.google.android.gms.auth.api.phone.SmsRetriever;
import com.google.android.gms.auth.blockstore.Blockstore;
import com.google.android.gms.auth.blockstore.BlockstoreClient;
import com.google.android.gms.auth.blockstore.RetrieveBytesRequest;
import com.google.android.gms.auth.blockstore.StoreBytesData;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.security.ProviderInstaller;
import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import java.util.TreeMap;
import java.util.function.Function;

/** Asks each service by a button, and shows what it answered. */
public class MainActivity extends Activity {
  private static final int CONSENT = 1;
  volatile String result;
  private TextView shown;

  private final BroadcastReceiver sms = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent) {
      Bundle extras = intent.getExtras();
      Status status = (Status) extras.get(SmsRetriever.EXTRA_STATUS);
      Intent consent = extras.getParcelable(SmsRetriever.EXTRA_CONSENT_INTENT);
      if (status.getStatusCode() != CommonStatusCodes.SUCCESS) say("sms " + CommonStatusCodes.getStatusCodeString(status.getStatusCode()));
      else if (consent != null && !"com.google.android.gms".equals(consent.resolveActivity(getPackageManager()).getPackageName())) say("sms not Google's");
      else if (consent != null) startActivityForResult(consent, CONSENT);
      else say("sms " + extras.getString(SmsRetriever.EXTRA_SMS_MESSAGE));
    }
  };

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout all = new LinearLayout(this);
    all.setOrientation(LinearLayout.VERTICAL);
    all.setFitsSystemWindows(true);
    all.addView(shown = new TextView(this));
    button(all, "Ads", this::advertisingId);
    button(all, "App set", this::appSetId);
    button(all, "Referrer", this::referrer);
    button(all, "Provider", this::provider);
    button(all, "Keep", () -> store("token", "secret"));
    button(all, "Kept", this::retrieve);
    button(all, "Scan code", () -> scan(Barcode.FORMAT_ALL_FORMATS));
    button(all, "Wait for SMS", this::retriever);
    button(all, "Ask for SMS", () -> consent(null));
    setContentView(all);
    registerReceiver(sms, new IntentFilter(SmsRetriever.SMS_RETRIEVED_ACTION), SmsRetriever.SEND_PERMISSION, null, RECEIVER_EXPORTED);
    say("ready");
  }

  private void button(LinearLayout all, String name, Runnable action) {
    Button b = new Button(this);
    b.setText(name);
    b.setAllCaps(false);
    b.setOnClickListener(v -> action.run());
    all.addView(b);
  }

  @Override
  protected void onDestroy() {
    unregisterReceiver(sms);
    super.onDestroy();
  }

  void say(String what) {
    runOnUiThread(() -> {
      shown.setText(what);
      result = what;
    });
  }

  private <T> void say(Task<T> task, String name, Function<T, String> words) {
    task.addOnCompleteListener(t -> {
      Exception e = t.isCanceled() ? null : t.getException();
      say(name + " " + (t.isCanceled() ? "canceled" : e == null ? words.apply(t.getResult())
          : e instanceof ApiException a ? "status " + a.getStatusCode() : e.toString()));
    });
  }

  void advertisingId() {
    new Thread(() -> {
      try {
        AdvertisingIdClient.Info info = AdvertisingIdClient.getAdvertisingIdInfo(this);
        say("ads " + info.getId() + " " + info.isLimitAdTrackingEnabled());
      } catch (Exception e) {
        say("ads " + e);
      }
    }).start();
  }

  void appSetId() {
    say(AppSet.getClient(this).getAppSetIdInfo(), "appset", i -> i.getId() + " " + i.getScope());
  }

  void referrer() {
    InstallReferrerClient client = InstallReferrerClient.newBuilder(this).build();
    client.startConnection(new InstallReferrerStateListener() {
      @Override
      public void onInstallReferrerSetupFinished(int code) {
        try {
          say("referrer " + (code == 0 ? client.getInstallReferrer().getInstallReferrer() : code));
        } catch (Exception e) {
          say("referrer " + e);
        }
        client.endConnection();
      }

      @Override
      public void onInstallReferrerServiceDisconnected() {}
    });
  }

  void provider() {
    new Thread(() -> {
      try {
        ProviderInstaller.installIfNeeded(getApplicationContext());
        say("provider installed");
      } catch (Exception e) {
        say("provider " + e);
      }
    }).start();
  }

  void store(String key, String value) {
    StoreBytesData.Builder data = new StoreBytesData.Builder().setBytes(value.getBytes());
    if (key != null) data.setKey(key);
    say(Blockstore.getClient(this).storeBytes(data.build()), "stored", String::valueOf);
  }

  void retrieve() {
    say(Blockstore.getClient(this).retrieveBytes(new RetrieveBytesRequest.Builder().setRetrieveAll(true).build()), "kept", r -> {
      StringBuilder out = new StringBuilder();
      new TreeMap<>(r.getBlockstoreDataMap()).forEach((key, value) -> out.append(out.isEmpty() ? "" : " ")
          .append(key.equals(BlockstoreClient.DEFAULT_BYTES_DATA_KEY) ? "default" : key).append('=').append(new String(value.getBytes())));
      return "[" + out + "]";
    });
  }

  void scan(int format) {
    say(GmsBarcodeScanning.getClient(this, new GmsBarcodeScannerOptions.Builder().setBarcodeFormats(format).build()).startScan(),
        "scanned", MainActivity::describe);
  }

  private static String describe(Barcode b) {
    String more = b.getUrl() != null ? b.getUrl().getUrl()
        : b.getWifi() != null ? b.getWifi().getSsid() + "/" + b.getWifi().getPassword() + "/" + b.getWifi().getEncryptionType()
        : b.getEmail() != null ? b.getEmail().getAddress() + "/" + b.getEmail().getSubject()
        : b.getPhone() != null ? b.getPhone().getNumber()
        : b.getSms() != null ? b.getSms().getPhoneNumber() + "/" + b.getSms().getMessage()
        : b.getGeoPoint() != null ? b.getGeoPoint().getLat() + "/" + b.getGeoPoint().getLng() : "";
    return b.getFormat() + " " + b.getValueType() + " " + b.getRawValue() + " " + b.getDisplayValue() + " " + more;
  }

  void retriever() {
    say(SmsRetriever.getClient(this).startSmsRetriever(), "waiting", v -> "for sms");
  }

  void consent(String sender) {
    say(SmsRetriever.getClient(this).startSmsUserConsent(sender), "waiting", v -> "to ask");
  }

  @Override
  protected void onActivityResult(int request, int code, Intent data) {
    if (request == CONSENT) say("consent " + (code == RESULT_OK ? data.getStringExtra(SmsRetriever.EXTRA_SMS_MESSAGE) : "denied"));
  }
}
