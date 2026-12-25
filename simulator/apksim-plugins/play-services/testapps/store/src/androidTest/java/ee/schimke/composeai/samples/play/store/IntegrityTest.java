package ee.schimke.composeai.samples.play.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Play Integrity's requests, answered by made-up verdicts. */
@RunWith(AndroidJUnit4.class)
public class IntegrityTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private static final String NONCE = "0123456789abcdef0123456789abcdef";
  private MainActivity activity;

  @Before
  public void launch() throws Exception {
    activity = (MainActivity) IN.startActivitySync(
        new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    next();  // billing is connected
  }

  private String next() throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  private String after(Runnable action) throws InterruptedException {
    IN.runOnMainSync(action);
    return next();
  }

  private static String integrity(String command) throws IOException {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(("apksim integrity " + command).trim()))) {
      return new String(in.readAllBytes()).trim();
    }
  }

  private static JSONObject verdict(String shown) throws JSONException {
    assertTrue(shown, shown.startsWith("token apksim-test-integrity."));
    JSONObject v = new JSONObject(new String(Base64.decode(shown.substring(shown.indexOf('.') + 1), Base64.URL_SAFE)));
    assertTrue(v.getJSONObject("testingDetails").getBoolean("isTestingResponse"));
    return v;
  }

  private static String device(JSONObject verdict) throws JSONException {
    return verdict.getJSONObject("deviceIntegrity").getJSONArray("deviceRecognitionVerdict").toString();
  }

  @Test
  public void aClassicTokenSaysWhatItIs() throws Exception {
    JSONObject v = verdict(after(() -> activity.classicToken(NONCE)));
    assertEquals("ee.schimke.composeai.samples.play.store", v.getJSONObject("requestDetails").getString("requestPackageName"));
    assertEquals(NONCE, v.getJSONObject("requestDetails").getString("nonce"));
    assertEquals("UNRECOGNIZED_VERSION", v.getJSONObject("appIntegrity").getString("appRecognitionVerdict"));
    assertEquals("1", v.getJSONObject("appIntegrity").getString("versionCode"));
    assertEquals(43, v.getJSONObject("appIntegrity").getJSONArray("certificateSha256Digest").getString(0).length());
    assertEquals("[\"MEETS_VIRTUAL_INTEGRITY\"]", device(v));
    assertEquals("UNEVALUATED", v.getJSONObject("accountDetails").getString("appLicensingVerdict"));
  }

  @Test
  public void aNonceHasItsLength() throws Exception {
    assertEquals("integrity -10", after(() -> activity.classicToken("abcd".repeat(5))));
    verdict(after(() -> activity.classicToken("abcd".repeat(6))));
    verdict(after(() -> activity.classicToken("abcd".repeat(166))));
    assertEquals("integrity -11", after(() -> activity.classicToken("abcd".repeat(167))));
    assertEquals("integrity -13", after(() -> activity.classicToken("abcde")));
  }

  @Test
  public void aStandardTokenNeedsItsProvider() throws Exception {
    assertEquals("integrity -16", after(() -> activity.prepareStandard(0)));
    assertEquals("prepared", after(() -> activity.prepareStandard(12345)));
    assertEquals("ok", integrity("device strong"));
    assertEquals("ok", integrity("app recognized"));
    assertEquals("ok", integrity("license licensed"));
    JSONObject v = verdict(after(() -> activity.standardToken("hash of the request")));
    assertEquals("hash of the request", v.getJSONObject("requestDetails").getString("requestHash"));
    assertEquals("PLAY_RECOGNIZED", v.getJSONObject("appIntegrity").getString("appRecognitionVerdict"));
    assertEquals("[\"MEETS_BASIC_INTEGRITY\",\"MEETS_DEVICE_INTEGRITY\",\"MEETS_STRONG_INTEGRITY\"]", device(v));
    assertEquals("LICENSED", v.getJSONObject("accountDetails").getString("appLicensingVerdict"));
    verdict(after(() -> activity.standardToken(null)));
    assertEquals("integrity -17", after(() -> activity.standardToken("\u00e9".repeat(251))));
    assertEquals("ok", integrity("expire"));
    assertEquals("integrity -19", after(() -> activity.standardToken("h")));
    assertEquals("prepared", after(() -> activity.prepareStandard(12345)));
    verdict(after(() -> activity.standardToken("h")));
  }

  @Test
  public void aRequestFailsAsAsked() throws Exception {
    after(() -> activity.prepareStandard(12345));
    assertEquals("ok", integrity("fail TOO_MANY_REQUESTS"));
    assertEquals("integrity -8", after(() -> activity.classicToken(NONCE)));
    assertEquals("integrity -8", after(() -> activity.prepareStandard(12345)));
    assertEquals("ok", integrity("fail client-transient-error"));
    assertEquals("integrity -17", after(() -> activity.classicToken(NONCE)));
    assertEquals("integrity -18", after(() -> activity.standardToken("h")));
    assertEquals("ok", integrity("fail PLAY_STORE_ACCOUNT_NOT_FOUND"));
    assertEquals("integrity -4", after(() -> activity.classicToken(NONCE)));
    verdict(after(() -> activity.standardToken("h")));
    assertTrue(integrity("fail NOTHING").startsWith("error: no such error"));
    assertEquals("ok", integrity("ok"));
    verdict(after(() -> activity.classicToken(NONCE)));
    assertEquals("device=virtual app=unrecognized license=unevaluated fail=none dialog=ask prepared=2 classic=4 standard=2", integrity(""));
  }

  /** The client starts its screen for a result, which a test run only records: the check script goes through one. */
  @Test
  public void thereIsNoDialogInATestRun() throws Exception {
    for (int type : new int[] {1, 2, 4, 5}) {
      verdict(after(() -> activity.classicToken(NONCE)));
      assertEquals("dialog 0", after(() -> activity.putRight(type)));
    }
  }
}
