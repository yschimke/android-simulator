package ee.schimke.composeai.samples.play.home;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.home.matter.Matter;
import com.google.android.gms.home.matter.commissioning.CommissioningRequest;
import com.google.android.gms.home.matter.commissioning.DeviceInfo;
import com.google.android.gms.home.matter.discovery.DnsSdServiceInfo;
import com.google.android.gms.home.matter.discovery.ResolveServiceRequest;
import com.google.android.gms.threadnetwork.GetAllActiveCredentialsRequest;
import com.google.android.gms.threadnetwork.ThreadBorderAgent;
import com.google.android.gms.threadnetwork.ThreadNetworkCredentials;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Matter devices and Thread networks, all made up. */
@RunWith(AndroidJUnit4.class)
public final class HomeTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private MainActivity app;

  @Before
  public void launch() {
    Adding.error = 0;
    Adding.heard = null;
    Adding.told = null;
    app = (MainActivity) IN.startActivitySync(new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  private void until(String what, BooleanSupplier so) throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && !so.getAsBoolean(); i++) never.await(10, TimeUnit.MILLISECONDS);
    assertTrue("no " + what + "; " + sh("matter") + "; " + sh("thread"), so.getAsBoolean());
  }

  private String after(Runnable action) throws Exception {
    app.result = null;
    IN.runOnMainSync(action);
    until("answer", () -> app.result != null);
    return app.result;
  }

  private static String sh(String command) throws IOException {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand("apksim " + command))) {
      return new String(in.readAllBytes()).trim();
    }
  }

  private void mine() {
    app.add(CommissioningRequest.builder().setDeviceNameHint("Plug").setOnboardingPayload("34970112332")
        .setCommissioningService(new ComponentName(app, Adding.class)).build());
  }

  @Test
  public void addsWhatTheCodeSays() throws Exception {
    assertEquals("added Lamp 65521 32768 256 in null token null", after(() -> app.add(CommissioningRequest.builder()
        .setOnboardingPayload(MainActivity.CODE).setDeviceNameHint("Lamp").build())));
    assertTrue(sh("matter"), sh("matter").contains("devices=[\"Lamp\" vendor=0xFFF1 product=0x8000 type=0x0100]"));
    assertEquals("added Matter device 4660 7 256 in null token null", after(() -> app.add(CommissioningRequest.builder()
        .setDeviceInfo(DeviceInfo.builder().setVendorId(0x1234).setProductId(7).build()).build())));
  }

  @Test
  public void addsWhatTheCommandSays() throws Exception {
    assertEquals("ok", sh("matter next vendor=0x1234 product=5 type=0x0302 room=Living_room Warm thing"));
    assertEquals("added Warm thing 4660 5 770 in Living room token null", after(() -> app.add(CommissioningRequest.builder().build())));
    assertTrue(sh("matter"), sh("matter").contains(" next=none "));
  }

  @Test
  public void theAppsServiceAddsItToo() throws Exception {
    assertEquals("added Plug 65521 32768 256 in Hall token token-1", after(this::mine));
    assertEquals("65521 32768 20202021 192.0.2.10 5540", Adding.heard);
    until("answer to the service", () -> "ok".equals(Adding.told));
    Adding.error = 1001;
    assertEquals("not added 1001", after(this::mine));
  }

  @Test
  public void aServiceThatIsNotThere() throws Exception {
    assertEquals("not added 8", after(() -> app.add(CommissioningRequest.builder().setCommissioningService(new ComponentName(app, "ee.schimke.composeai.samples.play.home.None")).build())));
  }

  @Test
  public void nothingIsAdded() throws Exception {
    sh("matter screen cancel");
    assertEquals("not added 16", after(this::mine));
    assertEquals("shared 0", after(app::share));
    sh("matter screen error 7");
    assertEquals("not added 7", after(this::mine));
    assertTrue(sh("matter"), sh("matter").contains(" devices=[] shared=[] "));
  }

  @Test
  public void aDeviceIsShared() throws Exception {
    sh("matter screen ok");
    assertEquals("shared -1", after(app::share));
    assertTrue(sh("matter"), sh("matter").contains(" shared=[Lamp] "));
  }

  @Test
  public void aServiceIsResolved() throws Exception {
    DnsSdServiceInfo[] found = new DnsSdServiceInfo[1];
    ResolveServiceRequest asked = ResolveServiceRequest.create("ABCD", "_matter._tcp");
    assertEquals("error 15", after(() -> app.hear(Matter.getDiscoveryClient(app).resolveService(asked))));
    assertEquals("ok", sh("matter service ABCD 192.0.2.7 5540 SII=500 T=1"));
    IN.runOnMainSync(() -> Matter.getDiscoveryClient(app).resolveService(asked).addOnSuccessListener(r -> found[0] = r.getServiceInfo()));
    until("service", () -> found[0] != null);
    assertEquals("ABCD", found[0].getInstanceName());
    assertEquals("_matter._tcp", found[0].getServiceType());
    assertEquals("192.0.2.7", found[0].getPrimaryNetworkLocation().getFormattedIpAddress());
    assertEquals(5540, found[0].getPrimaryNetworkLocation().getPort());
    assertEquals("500", found[0].getTxtAttributeValue("SII"));
  }

  @Test
  public void theHalfSheetIsSuppressed() throws Exception {
    assertEquals("ok null", after(() -> app.hear(Matter.getCommissioningClient(app).suppressHalfSheetNotification())));
  }

  @Test
  public void theAppsOwnNetworks() throws Exception {
    ThreadBorderAgent router = ThreadBorderAgent.newBuilder(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}).build();
    ThreadNetworkCredentials mine = ThreadNetworkCredentials.newRandomizedBuilder().setNetworkName("Mine").build();
    assertEquals("ok -1", after(() -> app.hear(app.thread.isPreferredCredentials(mine))));
    assertEquals("[]", after(() -> app.hear(app.thread.getAllCredentials())));
    assertEquals("ok null", after(() -> app.hear(app.thread.addCredentials(router, mine))));
    sh("thread new Theirs");
    assertEquals("[Mine]", after(() -> app.hear(app.thread.getAllCredentials())));
    assertEquals("ok 1", after(() -> app.hear(app.thread.isPreferredCredentials(mine))));
    assertEquals("ok 0", after(() -> app.hear(app.thread.isPreferredCredentials(ThreadNetworkCredentials.newRandomizedBuilder().build()))));
    assertEquals("Mine", after(() -> app.hear(app.thread.getCredentialsByBorderAgent(router).onSuccessTask(
        r -> com.google.android.gms.tasks.Tasks.forResult(r.getCredentials().getNetworkName())))).substring(3));
    assertEquals("ok null", after(() -> app.hear(app.thread.removeCredentials(router))));
    assertEquals("[]", after(() -> app.hear(app.thread.getAllCredentials())));
    assertEquals("ok 1", after(() -> app.hear(app.thread.isPreferredCredentials(mine))));
  }

  @Test
  public void othersNetworksAreAskedFor() throws Exception {
    assertEquals("none", after(app::preferred));
    assertTrue(sh("thread new Home"), sh("thread").contains(" \"Home\" "));
    sh("thread new id=00ff Office");
    assertEquals("network Home", after(app::preferred));
    sh("thread prefer 00ff");
    assertEquals("network Office", after(app::preferred));
    assertEquals("networks [Home, Office]", after(() -> app.networks(app.thread.getAllActiveCredentials(GetAllActiveCredentialsRequest.newBuilder().build()))));
    String home = sh("thread").replaceAll(".*\"Home\" ([0-9a-f]+).*", "$1");
    ThreadNetworkCredentials read = ThreadNetworkCredentials.fromActiveOperationalDataset(java.util.HexFormat.of().parseHex(home));
    assertEquals(15, read.getChannel());
    assertEquals("network Home", after(() -> app.network(read.getExtendedPanId())));
    assertEquals("none", after(() -> app.network(new byte[8])));
    sh("thread screen cancel");
    assertEquals("refused", after(app::preferred));
    sh("thread fail 44001");
    assertEquals("error 44001", after(app::preferred));
  }

  @Test
  public void theCommandsKnowWhatTheyAreTold() throws Exception {
    for (String wrong : new String[] {"now", "next", "next vendor=0x10000 A", "add room=Hall", "screen maybe", "screen ok 3", "service A nowhere 1", "service A 1.2.3.4 0", "clear now"}) {
      assertTrue(wrong, sh("matter " + wrong).startsWith("usage: matter"));
    }
    for (String wrong : new String[] {"now", "add", "add xyz", "prefer", "screen error", "fail", "fail now"}) {
      assertTrue(wrong, sh("thread " + wrong).startsWith("usage: thread"));
    }
    assertTrue(sh("thread add 0102").startsWith("error: no active dataset"));
    assertTrue(sh("thread new A name that is too long").startsWith("error: a network's name"));
    assertEquals("ok", sh("matter add A lamp"));
    assertTrue(sh("matter add A lamp").startsWith("error: there is a A lamp"));
    assertEquals("ok", sh("matter remove A lamp"));
  }
}
