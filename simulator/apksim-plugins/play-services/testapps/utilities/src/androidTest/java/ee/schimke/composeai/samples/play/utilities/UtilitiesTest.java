package ee.schimke.composeai.samples.play.utilities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.auth.blockstore.Blockstore;
import com.google.android.gms.auth.blockstore.DeleteBytesRequest;
import com.google.android.gms.common.moduleinstall.ModuleInstall;
import com.google.android.gms.common.moduleinstall.ModuleInstallClient;
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest;
import com.google.android.gms.common.Feature;
import com.google.android.gms.common.api.OptionalModuleApi;
import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** The small services without a screen; needs --start-activities, for the scanner's own activity. */
@RunWith(AndroidJUnit4.class)
public class UtilitiesTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private MainActivity activity;

  @Before
  public void launch() throws Exception {
    activity = (MainActivity) IN.startActivitySync(
        new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    next();
  }

  private String next() throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  private String after(Runnable action) throws InterruptedException {
    activity.result = null;
    IN.runOnMainSync(action);
    return next();
  }

  private String afterShell(String command, String answer) throws Exception {
    activity.result = null;
    assertEquals(answer, shell(command));
    return next();
  }

  private static String shell(String command) throws IOException {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(command))) {
      return new String(in.readAllBytes()).trim();
    }
  }

  private static <T> T await(Task<T> task) throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && !task.isComplete(); i++) never.await(10, TimeUnit.MILLISECONDS);
    assertTrue("no answer", task.isComplete());
    if (task.getException() != null) throw task.getException();
    return task.getResult();
  }

  @Test
  public void theAdvertisingIdIsTheUsersToReset() throws Exception {
    String first = after(activity::advertisingId);
    assertTrue(first, first.matches("ads [0-9a-f-]{36} false"));
    assertEquals(first, after(activity::advertisingId));
    assertEquals("ok", shell("apksim adid reset"));
    assertFalse(first.equals(after(activity::advertisingId)));
    assertEquals("ok", shell("apksim adid delete"));
    assertEquals("ads 00000000-0000-0000-0000-000000000000 true", after(activity::advertisingId));
    assertEquals("ok", shell("apksim adid 01234567-89ab-cdef-0123-456789abcdef"));
    assertEquals("ads 01234567-89ab-cdef-0123-456789abcdef false", after(activity::advertisingId));
  }

  @Test
  public void theAppSetIdStays() throws Exception {
    String first = after(activity::appSetId);
    assertTrue(first, first.matches("appset [0-9a-f-]{36} 1"));
    assertEquals(first, after(activity::appSetId));
  }

  @Test
  public void theReferrerIsTheStores() throws Exception {
    assertEquals("referrer utm_source=google-play&utm_medium=organic", after(activity::referrer));
    assertEquals("ok", shell("apksim referrer 'utm_source=news&utm_campaign=june'"));
    assertEquals("referrer utm_source=news&utm_campaign=june", after(activity::referrer));
  }

  @Test
  public void theProviderIsThere() throws Exception {
    assertEquals("provider installed", after(activity::provider));
  }

  @Test
  public void blocksAreKept() throws Exception {
    assertEquals("kept []", after(activity::retrieve));
    assertEquals("stored 6", after(() -> activity.store("token", "secret")));
    assertEquals("stored 3", after(() -> activity.store(null, "one")));
    assertEquals("ok", shell("apksim blockstore put old 'from before'"));
    assertEquals("kept [default=one old=from before token=secret]", after(activity::retrieve));
    assertEquals("default=one old=from before token=secret", shell("apksim blockstore"));
    var client = Blockstore.getClient(activity);
    assertEquals("one", new String(await(client.retrieveBytes())));
    assertTrue(await(client.isEndToEndEncryptionAvailable()));
    assertTrue(await(client.deleteBytes(new DeleteBytesRequest.Builder().setKeys(List.of("old")).build())));
    assertFalse(await(client.deleteBytes(new DeleteBytesRequest.Builder().setKeys(List.of("old")).build())));
    assertEquals("stored status 40000", after(() -> activity.store("big", "x".repeat(4001))));
    for (int i = 0; i < 14; i++) await(client.storeBytes(new com.google.android.gms.auth.blockstore.StoreBytesData.Builder().setBytes(new byte[1]).setKey("k" + i).build()));
    assertEquals("stored status 40001", after(() -> activity.store("more", "x")));
    assertEquals("stored 1", after(() -> activity.store("token", "x")));
    assertTrue(await(client.deleteBytes(new DeleteBytesRequest.Builder().setDeleteAll(true).build())));
    assertEquals("empty", shell("apksim blockstore"));
  }

  @Test
  public void aMessageWithTheAppsHashIsRetrieved() throws Exception {
    assertTrue(shell("apksim sms 555 hello 1234").contains("not waiting"));
    assertEquals("waiting for sms", after(activity::retriever));
    assertTrue(shell("apksim sms 555 hello 1234").contains("hash"));
    String hash = shell("apksim sms").replaceAll(".*hash=", "");
    assertEquals(11, hash.length());
    assertEquals("sms Your code is 1234 " + hash, afterShell("apksim sms 555 'Your code is 1234 {hash}'", "retrieved"));
    assertTrue(shell("apksim sms 555 'again {hash}'").contains("not waiting"));
    after(activity::retriever);
    assertEquals("sms TIMEOUT", afterShell("apksim sms timeout", "ok"));
  }

  @Test
  public void theUserIsAskedForOthers() throws Exception {
    assertEquals("waiting to ask", after(() -> activity.consent("555")));
    assertTrue(shell("apksim sms 444 'code 1234'").contains("waits for 555"));
    assertTrue(shell("apksim sms 555 'no code in it'").contains("no code"));
    activity.result = null;
    assertEquals("consent", shell("apksim sms 555 'your code: A1234'"));
    var allow = until("Allow");
    allow.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);
    assertEquals("consent your code: A1234", next());
  }

  private static android.view.accessibility.AccessibilityNodeInfo until(String text) throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 500; i++) {
      var root = IN.getUiAutomation().getRootInActiveWindow();
      if (root != null) {
        for (var n : root.findAccessibilityNodeInfosByText(text)) if (n.isClickable()) return n;
      }
      never.await(10, TimeUnit.MILLISECONDS);
    }
    throw new AssertionError("not shown: " + text);
  }

  @Test
  public void aCodeIsScanned() throws Exception {
    String[][] codes = {
      {"https://example.com/a", "256 8 https://example.com/a https://example.com/a https://example.com/a"},
      {"WIFI:T:WPA;S:My\\;net;P:pass;;", "256 9 WIFI:T:WPA;S:My\\;net;P:pass;; My;net My;net/pass/2"},
      {"mailto:a@example.com?subject=Hi%20you", "256 2 mailto:a@example.com?subject=Hi%20you a@example.com a@example.com/Hi you"},
      {"tel:+123", "256 4 tel:+123 +123 +123"},
      {"smsto:123:hi: you", "256 6 smsto:123:hi: you 123 123/hi: you"},
      {"geo:51.5,-0.12", "256 10 geo:51.5,-0.12 51.5,-0.12 51.5/-0.12"},
      {"WIFI:S:net;T:WEP;P:pass", "256 9 WIFI:S:net;T:WEP;P:pass net net/pass/3"},
      {"geo:1.2.3,4", "256 7 geo:1.2.3,4 geo:1.2.3,4 "},
      {"plain text", "256 7 plain text plain text "},
    };
    for (String[] code : codes) {
      assertEquals("ok", shell("apksim scan code '" + code[0] + "'"));
      assertEquals("scanned " + code[1], after(() -> activity.scan(Barcode.FORMAT_ALL_FORMATS)));
    }
    assertEquals("ok", shell("apksim scan code format=ean13 4006381333931"));
    assertEquals("scanned 32 5 4006381333931 4006381333931 ", after(() -> activity.scan(Barcode.FORMAT_EAN_13)));
    assertEquals("ok", shell("apksim scan cancel"));
    assertEquals("scanned canceled", after(() -> activity.scan(Barcode.FORMAT_ALL_FORMATS)));
  }

  @Test
  public void onlyTheScannersModuleIsThere() throws Exception {
    ModuleInstallClient client = ModuleInstall.getClient(activity);
    OptionalModuleApi scanner = GmsBarcodeScanning.getClient(activity);
    OptionalModuleApi faces = () -> new Feature[] {new Feature("vision.face", 1)};
    assertTrue(await(client.areModulesAvailable(scanner)).areModulesAvailable());
    assertFalse(await(client.areModulesAvailable(faces)).areModulesAvailable());
    assertTrue(await(client.installModules(ModuleInstallRequest.newBuilder().addApi(scanner).build())).areModulesAlreadyInstalled());
    String listened = "";
    try {
      await(client.installModules(ModuleInstallRequest.newBuilder().addApi(faces).setListener(u -> {}).build()));
    } catch (com.google.android.gms.common.api.ApiException e) {
      listened = e.getStatusCode() + "";
    }
    assertEquals("46000", listened);
    assertTrue(await(client.installModules(ModuleInstallRequest.newBuilder().addApi(scanner).setListener(u -> {}).build())).areModulesAlreadyInstalled());
  }
}
