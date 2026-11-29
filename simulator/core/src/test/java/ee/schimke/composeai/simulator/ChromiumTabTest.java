package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import ee.schimke.composeai.chromium.Chromium;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * The device browser's engine against a real headless Chromium and a page served from this JVM: a
 * button whose script navigates to an app's scheme, a link a server redirects to one, a field typed
 * into. Skipped where no Chromium is installed.
 */
public class ChromiumTabTest {

  private static final String PAGE =
      "<!doctype html><html><head><title>Sign in</title><meta name=viewport"
          + " content='width=device-width'></head><body style='margin:0'><input id=user"
          + " aria-label=Username style='display:block;width:300px;height:40px'><button id=go"
          + " style='display:block;width:300px;height:60px'"
          + " onclick=\"location.href='myapp://cb?x=1'\">Log in</button><a id=redirect"
          + " href='/redirect' style='display:block;height:60px'>Redirected</a><a id=next"
          + " href='/next' style='display:block;height:60px'>Next page</a><a id=again"
          + " href='/again' style='display:block;height:60px'>Same again</a><a id=app"
          + " href='intent://cb#Intent;scheme=myapp;end' style='display:block;height:60px'>Open"
          + " app</a><div style='height:3000px'></div></body></html>";

  private static HttpServer server;
  private static Chromium chromium;
  private static String base;

  @BeforeClass
  public static void start() throws Exception {
    assumeTrue("no Chromium installed", Chromium.find() != null);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> respond(exchange, 200, PAGE));
    server.createContext(
        "/next",
        exchange -> respond(exchange, 200, "<!doctype html><title>Next</title><p>Second page</p>"));
    server.createContext(
        "/redirect",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "myapp://cb?x=2");
          respond(exchange, 302, "");
        });
    server.createContext(
        "/again",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "myapp://cb?x=1");
          respond(exchange, 302, "");
        });
    server.start();
    // As the device reaches the host: 10.0.2.2 is the host's loopback.
    base = "http://10.0.2.2:" + server.getAddress().getPort();
    chromium = Chromium.shared();
  }

  @AfterClass
  public static void stop() {
    if (server != null) server.stop(0);
  }

  private static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body)
      throws java.io.IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
    exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static final class Recorder implements ChromiumTab.Listener {
    final BlockingQueue<String> external = new LinkedBlockingQueue<>();
    final BlockingQueue<String> navigated = new LinkedBlockingQueue<>();
    final BlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();

    @Override
    public void frame(byte[] jpeg) {
      frames.add(jpeg);
    }

    @Override
    public void navigated(String url, String title) {
      navigated.add(url + " " + title);
    }

    @Override
    public void external(String url) {
      external.add(url);
    }

    @Override
    public void closed() {}
  }

  private static ChromiumTab load(Recorder recorder) throws Exception {
    ChromiumTab tab = ChromiumTab.open(chromium, recorder, 360, 640, 2.0);
    tab.navigate(base + "/");
    awaitNavigated(recorder, "Sign in");
    return tab;
  }

  private static void awaitNavigated(Recorder recorder, String text) throws Exception {
    for (int i = 0; i < 100; i++) {
      String next = recorder.navigated.poll(100, TimeUnit.MILLISECONDS);
      if (next != null && next.contains(text)) return;
    }
    throw new AssertionError("never navigated to " + text);
  }

  private static JSONObject element(ChromiumTab tab, String text) {
    JSONArray elements = tab.elements();
    for (int i = 0; i < elements.length(); i++) {
      JSONObject element = elements.optJSONObject(i);
      if (text.equals(element.optString("text")) || text.equals(element.optString("hint"))) {
        return element;
      }
    }
    throw new AssertionError(text + " not among " + elements);
  }

  private static void tapOn(ChromiumTab tab, JSONObject element) {
    tab.tap(
        element.optDouble("x") + element.optDouble("w") / 2,
        element.optDouble("y") + element.optDouble("h") / 2);
  }

  @Test
  public void aScriptNavigationToAnAppSchemeIsHandedToTheDevice() throws Exception {
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      tapOn(tab, element(tab, "Log in"));
      assertEquals("myapp://cb?x=1", recorder.external.poll(10, TimeUnit.SECONDS));
      assertTrue(tab.url(), tab.url().startsWith(base));
      // Chromium never saw it as a navigation of its own (a full Chromium's external-protocol
      // dialog would take the tab's pointer input): the page still takes taps, the same link
      // again included.
      tapOn(tab, element(tab, "Log in"));
      assertEquals("myapp://cb?x=1", recorder.external.poll(10, TimeUnit.SECONDS));
      tapOn(tab, element(tab, "Next page"));
      awaitNavigated(recorder, "Next");
    }
  }

  @Test
  public void anAppLinkIsReportedWhileTheTabIsBusy() throws Exception {
    // resize() holds the tab's monitor across its CDP calls; the socket's thread, reporting an
    // app's link meanwhile, must not wait for that monitor, or the answer resize() waits for never
    // comes.
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      JSONObject logIn = element(tab, "Log in");
      synchronized (tab) {
        tapOn(tab, logIn);
        assertEquals("myapp://cb?x=1", recorder.external.poll(10, TimeUnit.SECONDS));
        // And the socket still answers a call made while the monitor is held.
        assertEquals("Sign in", tab.evaluate("document.title"));
      }
    }
  }

  @Test
  public void aLinkToAnAppSchemeIsHandedToTheDevice() throws Exception {
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      tapOn(tab, element(tab, "Open app"));
      assertEquals(
          "intent://cb#Intent;scheme=myapp;end", recorder.external.poll(10, TimeUnit.SECONDS));
      tapOn(tab, element(tab, "Next page"));
      awaitNavigated(recorder, "Next");
    }
  }

  @Test
  public void aDragScrollsThePage() throws Exception {
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      tab.scroll(100, 400, 0, -300);
      double scrolled = 0;
      for (int i = 0; i < 50 && scrolled < 1; i++) {
        recorder.frames.poll(100, TimeUnit.MILLISECONDS);
        scrolled = ((Number) tab.evaluate("scrollY")).doubleValue();
      }
      assertTrue("scrollY " + scrolled, scrolled > 100);
    }
  }

  @Test
  public void aServerRedirectToAnAppSchemeIsHandedToTheDevice() throws Exception {
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      tapOn(tab, element(tab, "Redirected"));
      assertEquals("myapp://cb?x=2", recorder.external.poll(10, TimeUnit.SECONDS));
      tapOn(tab, element(tab, "Next page"));
      awaitNavigated(recorder, "Next");
    }
  }

  @Test
  public void aServerRedirectToTheUrlALinkReachedIsHandedToTheDeviceToo() throws Exception {
    // The device refused the link (nothing to do here: the page stays either way); a server's
    // redirect to the same URL is another navigation, failed in Chromium, so it must come too.
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      tapOn(tab, element(tab, "Log in"));
      assertEquals("myapp://cb?x=1", recorder.external.poll(10, TimeUnit.SECONDS));
      tapOn(tab, element(tab, "Same again"));
      assertEquals("myapp://cb?x=1", recorder.external.poll(10, TimeUnit.SECONDS));
    }
  }

  @Test
  public void typedTextReachesTheFocusedField() throws Exception {
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      JSONObject field = element(tab, "Username");
      assertTrue(field.optBoolean("editable"));
      tapOn(tab, field);
      tab.insertText("restore");
      assertEquals("restore", tab.evaluate("document.getElementById('user').value"));
      tab.key("Backspace", "Backspace", 8, 0);
      assertEquals("restor", tab.evaluate("document.getElementById('user').value"));
      assertTrue(element(tab, "Username").optBoolean("focused"));
    }
  }

  @Test
  public void backGoesBackInHistoryThenNoFurther() throws Exception {
    Recorder recorder = new Recorder();
    try (ChromiumTab tab = load(recorder)) {
      assertNotNull("a screencast frame", recorder.frames.poll(10, TimeUnit.SECONDS));
      tapOn(tab, element(tab, "Next page"));
      awaitNavigated(recorder, "Next");
      recorder.navigated.clear();
      assertTrue(tab.back());
      awaitNavigated(recorder, "Sign in");
      assertFalse(tab.back());
      assertTrue(tab.capture("png", 5_000).length > 0);
    }
  }
}
