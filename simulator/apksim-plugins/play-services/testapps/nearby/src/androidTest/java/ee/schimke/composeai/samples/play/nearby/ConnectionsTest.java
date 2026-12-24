package ee.schimke.composeai.samples.play.nearby;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class ConnectionsTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private static final String[] RUNTIME = {"BLUETOOTH_ADVERTISE", "BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "NEARBY_WIFI_DEVICES", "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION"};
  private MainActivity app;

  @Before
  public void launch() {
    for (String p : RUNTIME) IN.getUiAutomation().grantRuntimePermission(IN.getTargetContext().getPackageName(), "android.permission." + p);
    app = (MainActivity) IN.startActivitySync(new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  @After
  public void stop() {
    on(() -> app.nearby.stopAllEndpoints());
  }

  private void until(String what, BooleanSupplier so) throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    boolean[] is = new boolean[1];
    for (int i = 0; i < 1000; i++) {
      IN.runOnMainSync(() -> is[0] = so.getAsBoolean());
      if (is[0]) return;
      never.await(10, TimeUnit.MILLISECONDS);
    }
    throw new AssertionError("no " + what + "; heard " + app.heard + "; " + nearby(""));
  }

  private void heard(String what) throws Exception {
    until(what, () -> app.heard.contains(what));
  }

  private void on(Runnable action) {
    IN.runOnMainSync(action);
  }

  private static String nearby(String command) throws Exception {
    return shell(("apksim nearby " + command).trim());
  }

  private static String shell(String command) throws Exception {
    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(command))) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
    }
  }

  /** Connected to Alice, whom the app found. */
  private void connected() throws Exception {
    nearby("add Alice");
    on(() -> app.told("discover", app.discover()));
    heard("found Alice " + MainActivity.SERVICE);
    on(() -> app.told("connect", app.connect()));
    heard("result 0");
    on(() -> app.heard.clear());
  }

  private void send(Payload p) {
    on(() -> app.told("send", app.nearby.sendPayload(app.endpoint, p)));
  }

  @Test
  public void findsAndLoses() throws Exception {
    on(() -> app.told("discover", app.discover()));
    heard("discover 0");
    nearby("add Bob");
    heard("found Bob " + MainActivity.SERVICE);
    nearby("add service=another.app Carol");
    nearby("remove Bob");
    heard("lost");
    assertFalse("" + app.heard, app.heard.contains("found Carol " + MainActivity.SERVICE));
    on(() -> app.told("again", app.discover()));
    heard("again 8002");
  }

  @Test
  public void connectsAndIsLeft() throws Exception {
    nearby("add id=CAFE Alice");
    on(() -> app.told("discover", app.discover()));
    heard("found Alice " + MainActivity.SERVICE);
    assertEquals("CAFE", app.endpoint);
    on(() -> {
      app.nearby.stopDiscovery();
      app.told("connect", app.connect());
    });
    heard("asking Alice 4");
    heard("result 0");
    heard("bandwidth 3");
    on(() -> app.told("twice", app.connect()));
    heard("twice 8003");
    nearby("disconnect Alice");
    heard("disconnected");
    assertTrue(nearby(""), nearby("").contains("\"Alice\" found"));
  }

  @Test
  public void isAsked() throws Exception {
    nearby("add Alice Smith");
    assertTrue(nearby("connect Alice Smith").startsWith("error"));
    on(() -> app.told("advertise", app.advertise()));
    heard("advertise 0");
    assertEquals("ok", nearby("connect Alice Smith"));
    heard("asked by Alice Smith 4");
    heard("result 0");
    assertTrue(nearby(""), nearby("").contains("advertising=" + MainActivity.SERVICE + " as=\"This phone\""));
    assertEquals("ok", nearby("send Alice Smith good day"));
    heard("payload 1 good day");
  }

  @Test
  public void bothMustAccept() throws Exception {
    nearby("answer ask");
    nearby("add Alice");
    on(() -> app.told("discover", app.discover()));
    heard("found Alice " + MainActivity.SERVICE);
    on(() -> app.told("connect", app.connect()));
    heard("asking Alice 4");
    until("the app's yes", () -> app.heard.contains("connect 0"));
    assertFalse("" + app.heard, app.heard.contains("result 0"));
    assertEquals("ok", nearby("reject Alice"));
    heard("result 8004");
    nearby("answer accept");
    app.accepts = false;
    on(() -> app.heard.clear());
    on(() -> app.told("connect", app.connect()));
    heard("asking Alice 4");
    on(() -> app.told("reject", app.nearby.rejectConnection(app.endpoint)));
    heard("result 8004");
    heard("reject 0");
  }

  @Test
  public void refusedOnceTheAppAccepts() throws Exception {
    nearby("answer reject");
    nearby("add Alice");
    on(() -> app.told("discover", app.discover()));
    heard("found Alice " + MainActivity.SERVICE);
    app.accepts = false;
    on(() -> app.told("connect", app.connect()));
    heard("asking Alice 4");
    on(() -> app.told("accept", app.nearby.acceptConnection(app.endpoint, app.payloads)));
    heard("accept 0");
    heard("result 8004");
  }

  @Test
  public void refusals() throws Exception {
    on(() -> app.told("unknown", app.nearby.requestConnection("This phone", "XXXX", app.lifecycle)));
    heard("unknown 8011");
    on(() -> app.told("nobody", app.nearby.sendPayload("XXXX", Payload.fromBytes(new byte[1]))));
    heard("nobody 8011");
    on(() -> app.told("advertise", app.advertise()));
    heard("advertise 0");
    on(() -> app.told("other", app.discover(Strategy.P2P_STAR)));
    heard("other 8008");
    nearby("fail 8007");
    on(() -> app.told("radio", app.discover()));
    heard("radio 8007");
  }

  @Test
  public void bytes() throws Exception {
    connected();
    send(Payload.fromBytes("hello\nthere".getBytes(StandardCharsets.UTF_8)));
    heard("send 0");
    heard("transfer 1 11/11");
    assertTrue(nearby(""), nearby("").endsWith("sent=[Alice bytes \"hello\\nthere\"]"));
    byte[] large = "x".repeat(100_000).getBytes(StandardCharsets.UTF_8);
    send(Payload.fromBytes(large));
    heard("transfer 1 100000/100000");
    nearby("send-bytes Alice AAEC");
    until("bytes", () -> !app.received.isEmpty());
    assertEquals(3, app.received.get(0).asBytes().length);
    nearby("transfer fail");
    send(Payload.fromBytes(new byte[5]));
    heard("transfer 2 0/5");
  }

  @Test
  public void aFileOut() throws Exception {
    connected();
    File f = new File(app.getCacheDir(), "photo.jpg");
    Files.write(f.toPath(), new byte[300_000]);
    Payload p = Payload.fromFile(f);
    on(() -> app.told("send", app.nearby.sendPayload(Collections.singletonList(app.endpoint), p)));
    heard("transfer 1 300000/300000");
    assertTrue(app.updates.stream().anyMatch(u -> u.getStatus() == PayloadTransferUpdate.Status.IN_PROGRESS && u.getPayloadId() == p.getId()));
    assertTrue(nearby(""), nearby("").endsWith("sent=[Alice file photo.jpg 300000 bytes]"));
  }

  @Test
  public void oneFileToTwoPhonesAndAgain() throws Exception {
    connected();
    String alice = app.endpoint;
    nearby("add Bob");
    heard("found Bob " + MainActivity.SERVICE);
    on(() -> app.told("connect", app.connect()));
    heard("result 0");
    File f = new File(app.getCacheDir(), "film.mp4");
    Files.write(f.toPath(), new byte[3_000_000]);
    Payload p = Payload.fromFile(f);
    on(() -> {
      app.nearby.sendPayload(alice, p);
      app.nearby.sendPayload(app.endpoint, p);
    });
    until("both", () -> app.heard.stream().filter("transfer 1 3000000/3000000"::equals).count() == 2);
    on(() -> app.nearby.sendPayload(alice, p));
    until("a third", () -> app.heard.stream().filter("transfer 1 3000000/3000000"::equals).count() == 3);
  }

  @Test
  public void aFileIn() throws Exception {
    connected();
    File f = new File(app.getCacheDir(), "notes.txt");
    Files.write(f.toPath(), List.of("one", "two"));
    assertEquals("ok", nearby("send-file Alice " + f));
    heard("transfer 1 8/8");
    Payload.File in = app.received.get(0).asFile();
    assertEquals(8, in.getSize());
    Uri uri = in.asUri();
    try (InputStream s = app.getContentResolver().openInputStream(uri)) {
      assertEquals("one\ntwo\n", new String(s.readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals(8, in.asParcelFileDescriptor().getStatSize());
    nearby("send-file Alice " + f);
    until("another", () -> app.received.size() == 2);
    assertFalse(uri.equals(app.received.get(1).asFile().asUri()));
  }

  /** Longer than a pipe holds, and not read: it is on its way until the phone leaves. */
  @Test
  public void aStreamIsCutOff() throws Exception {
    connected();
    nearby("send-stream Alice " + "a".repeat(100_000));
    until("a stream", () -> !app.received.isEmpty());
    assertFalse("" + app.heard, app.heard.stream().anyMatch(h -> h.startsWith("transfer ")));
    nearby("disconnect Alice");
    until("its end", () -> app.heard.contains("transfer 2 0/-1"));
  }

  @Test
  public void streams() throws Exception {
    connected();
    send(Payload.fromStream(new ByteArrayInputStream("a voice".getBytes(StandardCharsets.UTF_8))));
    heard("transfer 1 7/-1");
    assertTrue(nearby(""), nearby("").endsWith("sent=[Alice stream 7 bytes \"a voice\"]"));
    nearby("send-stream Alice another voice");
    until("a stream", () -> !app.received.isEmpty());
    try (InputStream s = app.received.get(0).asStream().asInputStream()) {
      assertEquals("another voice", new String(s.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  public void aStreamThatBreaks() throws Exception {
    connected();
    send(Payload.fromStream(new InputStream() {
      private int read;

      @Override
      public int read() throws IOException {
        if (read++ == 3) throw new IOException("broken on purpose");
        return 'a';
      }

      @Override
      public int read(byte[] b, int at, int n) throws IOException {
        b[at] = (byte) read();
        return 1;
      }
    }));
    heard("transfer 2 3/-1");
  }

  /** The app's microphone, say: it is open, and silent. */
  @Test
  public void cancelsAndLeavesSilentStreams() throws Exception {
    connected();
    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
    Payload p = Payload.fromStream(pipe[0]);
    send(p);
    heard("send 0");
    on(() -> app.nearby.cancelPayload(p.getId()));
    heard("transfer 4 0/-1");
    ParcelFileDescriptor[] other = ParcelFileDescriptor.createPipe();
    send(Payload.fromStream(other[0]));
    until("both sent", () -> app.heard.stream().filter("send 0"::equals).count() == 2);
    nearby("disconnect Alice");
    heard("transfer 2 0/-1");
    heard("disconnected");
    pipe[1].close();
    other[1].close();
  }

  @Test
  public void cancelsAStream() throws Exception {
    connected();
    InputStream endless = new InputStream() {
      @Override
      public int read() throws IOException {
        try {
          Thread.sleep(1);
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
        return 'a';
      }

      @Override
      public int read(byte[] b, int at, int n) throws IOException {
        b[at] = (byte) read();
        return 1;
      }
    };
    Payload p = Payload.fromStream(endless);
    send(p);
    until("progress", () -> !app.updates.isEmpty());
    on(() -> app.told("cancel", app.nearby.cancelPayload(p.getId())));
    heard("cancel 0");
    until("the end", () -> app.updates.get(app.updates.size() - 1).getStatus() == PayloadTransferUpdate.Status.CANCELED);
  }
}
