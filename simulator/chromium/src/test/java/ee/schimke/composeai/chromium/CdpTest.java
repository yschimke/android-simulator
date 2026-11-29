package ee.schimke.composeai.chromium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

/**
 * The DevTools client against a scripted endpoint ({@link FakeDevTools}): answers, errors,
 * timeouts, sessions, and the threads it delivers on. No Chromium needed.
 */
public class CdpTest {

  private FakeDevTools browser;
  private Cdp cdp;

  @After
  public void stop() throws Exception {
    if (cdp != null) cdp.close();
    if (browser != null) browser.close();
  }

  private void start(FakeDevTools.Script script) throws Exception {
    browser = new FakeDevTools(script);
    cdp = Cdp.connect(browser.url());
  }

  private static JSONObject answer(JSONObject command, JSONObject result) {
    return new JSONObject().put("id", command.getInt("id")).put("result", result);
  }

  private static JSONObject event(String method, String sessionId, JSONObject params) {
    JSONObject event = new JSONObject().put("method", method).put("params", params);
    if (sessionId != null) event.put("sessionId", sessionId);
    return event;
  }

  @Test
  public void aCommandIsAnsweredWithItsResult() throws Exception {
    start(
        (browser, command) ->
            browser.send(
                answer(command, new JSONObject().put("echo", command.getString("method")))));
    assertEquals("Browser.getVersion", cdp.call("", "Browser.getVersion", null).getString("echo"));
  }

  @Test
  public void theReceiverNeverWaitsForALockTheCallerHolds() throws Exception {
    // The browser reports an event before it answers, as Chromium reports a page's navigation
    // before it answers the click that caused it. The event's listener wants the lock the caller
    // holds while it waits for that answer (#118: the device browser's tab monitor, held across
    // resize()'s calls). The answer must still come.
    start(
        (browser, command) -> {
          browser.send(event("Page.frameRequestedNavigation", "page", new JSONObject()));
          browser.send(answer(command, new JSONObject().put("done", true)));
        });
    Object tabLock = new Object();
    CountDownLatch heard = new CountDownLatch(1);
    cdp.listen(
        "page",
        (method, params) -> {
          synchronized (tabLock) {
            heard.countDown();
          }
        });
    synchronized (tabLock) {
      JSONObject result = cdp.call("page", "Input.dispatchMouseEvent", null, 5_000);
      assertTrue(result.getBoolean("done"));
      assertEquals("the listener waits for the lock", 1, heard.getCount());
    }
    assertTrue("then hears its event", heard.await(5, TimeUnit.SECONDS));
  }

  @Test
  public void aListenerMayCallTheBrowser() throws Exception {
    start(
        (browser, command) -> {
          if (command.getString("method").equals("Target.setDiscoverTargets")) {
            browser.send(answer(command, new JSONObject()));
            browser.send(event("Target.targetCreated", null, new JSONObject()));
          } else {
            browser.send(answer(command, new JSONObject().put("targetInfos", 1)));
          }
        });
    BlockingQueue<Integer> answers = new LinkedBlockingQueue<>();
    cdp.listen(
        "",
        (method, params) ->
            answers.add(cdp.call("", "Target.getTargets", null, 5_000).getInt("targetInfos")));
    cdp.call("", "Target.setDiscoverTargets", new JSONObject().put("discover", true));
    assertEquals(Integer.valueOf(1), answers.poll(5, TimeUnit.SECONDS));
  }

  @Test
  public void eachSessionHearsItsOwnEventsInOrder() throws Exception {
    start(
        (browser, command) -> {
          browser.send(event("Page.one", "a", new JSONObject().put("n", 1)));
          browser.send(event("Page.two", "b", new JSONObject().put("n", 2)));
          browser.send(event("Target.three", null, new JSONObject().put("n", 3)));
          browser.send(event("Page.four", "a", new JSONObject().put("n", 4)));
          browser.send(answer(command, new JSONObject()));
        });
    List<String> a = new CopyOnWriteArrayList<>();
    List<String> browserWide = new CopyOnWriteArrayList<>();
    List<String> every = new CopyOnWriteArrayList<>();
    CountDownLatch all = new CountDownLatch(4);
    cdp.listen("a", (method, params) -> a.add(method));
    cdp.listen("", (method, params) -> browserWide.add(method));
    cdp.listenAll(
        (session, method, params) -> {
          every.add(session + ":" + method);
          all.countDown();
        });
    cdp.call("", "Test.go", null);
    assertTrue(all.await(5, TimeUnit.SECONDS));
    assertEquals(List.of("Page.one", "Page.four"), a);
    assertEquals(List.of("Target.three"), browserWide);
    assertEquals(List.of("a:Page.one", "b:Page.two", ":Target.three", "a:Page.four"), every);
  }

  @Test
  public void anErrorIsACdpExceptionAndSilenceATimeout() throws Exception {
    start(
        (browser, command) -> {
          if (command.getString("method").equals("Page.navigate")) {
            browser.send(
                new JSONObject()
                    .put("id", command.getInt("id"))
                    .put("error", new JSONObject().put("message", "Cannot navigate")));
          }
          // Anything else is never answered.
        });
    try {
      cdp.call("page", "Page.navigate", null);
      fail("refused");
    } catch (Cdp.CdpException e) {
      assertEquals("Cannot navigate", e.getMessage());
    }
    try {
      cdp.call("page", "Page.reload", null, 200);
      fail("unanswered");
    } catch (IllegalStateException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("no answer in 200 ms"));
    }
  }

  @Test
  public void aBrowserThatGoesFailsWhatWaitsAndSaysSo() throws Exception {
    CountDownLatch asked = new CountDownLatch(1);
    start((browser, command) -> asked.countDown());
    CountDownLatch gone = new CountDownLatch(1);
    cdp.onClose(gone::countDown);
    Thread hangUp =
        new Thread(
            () -> {
              try {
                asked.await(5, TimeUnit.SECONDS);
                browser.hangUp();
              } catch (Exception e) {
                // The call below fails the test.
              }
            });
    hangUp.start();
    try {
      cdp.call("", "Browser.getVersion", null, 10_000);
      fail("the browser went");
    } catch (RuntimeException e) {
      assertFalse(e.getMessage(), e.getMessage().contains("no answer"));
    }
    assertTrue(gone.await(5, TimeUnit.SECONDS));
    assertFalse(cdp.isOpen());
    try {
      cdp.call("", "Browser.getVersion", null);
      fail("closed");
    } catch (IllegalStateException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("gone"));
    }
  }
}
