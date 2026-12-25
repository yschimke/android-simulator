package ee.schimke.composeai.simulator.privacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.Cursor;
import android.location.Location;
import android.location.LocationManager;
import android.os.Environment;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class PrivacyAuditRobolectricTest {

  @BeforeEach
  public void setUp() {
    PrivacyAudit.reset();
  }

  @AfterEach
  public void tearDown() {
    PrivacyAudit.reset();
  }

  @Test
  public void seedsCanariesAndScansFilesLogsAndIntents() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    PrivacyAudit audit = PrivacyAudit.getOrCreate(app);
    audit.enable(PrivacyCanaries.defaults());

    // 1. Android ID
    assertEquals(
        PrivacyCanaries.DEFAULT_ANDROID_ID,
        Settings.Secure.getString(app.getContentResolver(), Settings.Secure.ANDROID_ID));

    // 2. AccountManager
    AccountManager am = app.getSystemService(AccountManager.class);
    Account[] accounts = am.getAccountsByType("com.google");
    assertTrue(accounts.length >= 1);
    assertEquals(PrivacyCanaries.DEFAULT_EMAIL, accounts[0].name);

    // 3. TelephonyManager
    TelephonyManager tm = app.getSystemService(TelephonyManager.class);
    assertEquals(PrivacyCanaries.DEFAULT_PHONE, tm.getLine1Number());
    assertEquals(PrivacyCanaries.DEFAULT_IMEI, tm.getImei());

    // 4. LocationManager
    LocationManager lm = app.getSystemService(LocationManager.class);
    Location loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
    assertNotNull(loc);
    assertEquals(PrivacyCanaries.DEFAULT_LATITUDE, loc.getLatitude(), 1e-6);
    assertEquals(PrivacyCanaries.DEFAULT_LONGITUDE, loc.getLongitude(), 1e-6);

    // 5. Contacts provider
    try (Cursor cursor =
        app.getContentResolver()
            .query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, null, null, null, null)) {
      assertNotNull(cursor);
      assertTrue(cursor.moveToFirst());
      int nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME);
      int numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
      assertEquals(PrivacyCanaries.DEFAULT_CONTACT_NAME, cursor.getString(nameIdx));
      assertEquals(PrivacyCanaries.DEFAULT_CONTACT_PHONE, cursor.getString(numIdx));
    }

    // 6. Clipboard
    ClipboardManager cm = app.getSystemService(ClipboardManager.class);
    ClipData clip = cm.getPrimaryClip();
    assertNotNull(clip);
    assertEquals(PrivacyCanaries.DEFAULT_CLIPBOARD, clip.getItemAt(0).getText().toString());

    // 7. Shared storage canary file
    File shared =
        new File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            PrivacyCanaries.DEFAULT_SHARED_FILE_NAME);
    assertTrue(shared.isFile());
    assertEquals(
        PrivacyCanaries.DEFAULT_SHARED_FILE_CONTENT,
        Files.readString(shared.toPath(), StandardCharsets.UTF_8));

    // 8. Egress detection: written file, log line, and inter-app intent
    File leaked = new File(app.getFilesDir(), "cache_dump.txt");
    Files.writeString(
        leaked.toPath(), "saved_email=" + PrivacyCanaries.DEFAULT_EMAIL, StandardCharsets.UTF_8);
    Log.i("LeakyTag", "clipboard=" + PrivacyCanaries.DEFAULT_CLIPBOARD);
    Intent external =
        new Intent("com.other.app.TRACK")
            .setPackage("com.other.app")
            .putExtra("imei", PrivacyCanaries.DEFAULT_IMEI);
    PrivacyAudit.recordIntent("broadcast", external);

    audit.scanFiles();
    audit.scanLogs();

    assertTrue(
        audit.egress().stream()
            .anyMatch(e -> e.channel().equals("file") && e.canaryId().equals("email")));
    assertTrue(
        audit.egress().stream()
            .anyMatch(e -> e.channel().equals("log") && e.canaryId().equals("clipboard")));
    assertTrue(
        audit.egress().stream()
            .anyMatch(
                e ->
                    e.channel().equals("intent:broadcast")
                        && e.destination().equals("com.other.app")
                        && e.canaryId().equals("imei")));
  }

  @Test
  public void recordsSdkTelemetryCanaryEgressAndConsentOrdering() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    PrivacyAudit audit = PrivacyAudit.getOrCreate(app);
    java.util.List<org.json.JSONObject> events = new java.util.ArrayList<>();
    PrivacyAudit.attachEventSink(app, events::add);
    audit.enable(PrivacyCanaries.defaults());

    // Pre-consent Firebase Analytics call sending canary email + Advertising ID
    PrivacyAudit.recordSdkTelemetry(
        "com.google.firebase.analytics",
        "app-measurement.com",
        "firebase",
        "logEvent(app_open)",
        "email="
            + PrivacyCanaries.DEFAULT_EMAIL
            + " adid="
            + PrivacyCanaries.DEFAULT_ADVERTISING_ID);

    assertEquals(2, audit.egress().size());
    assertEquals(1, audit.trackerCalls().size());
    assertTrue(audit.egress().stream().allMatch(PrivacyAudit.EgressRecord::beforeConsent));
    assertTrue(
        audit.egress().stream()
            .anyMatch(
                e ->
                    e.sdk().id().equals("com.google.firebase.analytics")
                        && e.canaryId().equals("advertising_id")
                        && e.destination().equals("app-measurement.com")));
    assertTrue(
        audit.egress().stream()
            .anyMatch(
                e ->
                    e.sdk().id().equals("com.google.firebase.analytics")
                        && e.canaryId().equals("email")));

    java.util.List<org.json.JSONObject> violations =
        audit.preConsentViolations(
            java.util.Collections.emptySet(), java.util.Collections.emptySet());
    assertTrue(!violations.isEmpty());
    assertTrue(!events.isEmpty());

    // Clear, mark consent granted, then send post-consent event -> no pre-consent violations
    audit.command(new org.json.JSONObject().put("clear", true));
    audit.command(
        new org.json.JSONObject().put("consentGranted", true).put("consentLabel", "Accept"));
    PrivacyAudit.recordSdkTelemetry(
        "com.google.android.gms.ads",
        "googleads.g.doubleclick.net",
        "ads",
        "MobileAds.initialize",
        PrivacyCanaries.DEFAULT_ADVERTISING_ID);

    assertEquals(1, audit.egress().size());
    assertTrue(!audit.egress().get(0).beforeConsent());
    assertTrue(
        audit
            .preConsentViolations(
                java.util.Collections.emptySet(), java.util.Collections.emptySet())
            .isEmpty());
  }
}
